package com.chessoverlay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class Feat(val v: FloatArray, val ink: Float) {
    val score: Float = v.sum()
}

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var latest: Image? = null
    private val lock = Any()
    private var sw = 0
    private var sh = 0

    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private lateinit var fenView: TextView
    private lateinit var sideBtn: Button
    private lateinit var turnBtn: Button
    private var arrowView: ArrowView? = null
    private var selectView: SelectView? = null
    private lateinit var prefs: SharedPreferences

    // 0 = auto, 1 = white, 2 = black
    private var sideMode = 0
    private var turnMode = 0
    private var speedMode = 0
    private lateinit var speedBtn: Button

    private var boardRect: Rect? = null
    private val templates = arrayOfNulls<FloatArray>(12)
    private var occThr = 0f
    private var inkThr = floatArrayOf(0f, 0f)
    private var lightC = intArrayOf(0, 0, 0)
    private var darkC = intArrayOf(0, 0, 0)
    private var hasColors = false

    // engine (Stockfish inside a hidden WebView)
    private var proc: Process? = null
    private var procOut: OutputStream? = null
    private var watchBusy = false
    private var engineReady = false
    private var engineErr = ""
    private var engineCb: ((String?, String) -> Unit)? = null
    private var lastScore = ""
    private var apiErr = ""

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun readData(i: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra("data", Intent::class.java)
        else i.getParcelableExtra<Intent>("data")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY
        val ch = NotificationChannel("chess", "Chess Helper", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val n = Notification.Builder(this, "chess")
            .setContentTitle("Chess Helper chal raha hai")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent.getIntExtra("code", 0)
        val data = readData(intent)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("chess", MODE_PRIVATE)
        val b = wm.currentWindowMetrics.bounds
        sw = b.width()
        sh = b.height()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { ui.post { stopSelf() } }
        }, ui)

        val rd = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        reader = rd
        rd.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (e: Exception) { null }
            if (img != null) {
                synchronized(lock) {
                    latest?.close()
                    latest = img
                }
            }
        }, ui)
        vdisplay = proj.createVirtualDisplay(
            "chess", sw, sh, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rd.surface, null, null
        )

        loadPrefs()
        buildPanel()
        startEngine()
        ui.postDelayed(watchRun, 3000)
        return START_NOT_STICKY
    }

    // ---------- Engine (offline Stockfish) ----------
    private fun sendCmd(c: String) {
        try {
            procOut?.write((c + "\n").toByteArray())
            procOut?.flush()
        } catch (e: Exception) { }
    }

    private fun startEngine() {
        Thread {
            try {
                val exe = File(applicationInfo.nativeLibraryDir, "libstockfish.so")
                if (!exe.exists()) { engineErr = "engine file nahi mili"; return@Thread }
                val p = ProcessBuilder(exe.absolutePath).redirectErrorStream(true).start()
                proc = p
                procOut = p.outputStream
                sendCmd("uci")
                val rd = p.inputStream.bufferedReader()
                while (true) {
                    val line = rd.readLine() ?: break
                    ui.post { onEngineLine(line) }
                }
                engineReady = false
                engineErr = "engine band ho gaya"
            } catch (e: Exception) {
                engineErr = e.javaClass.simpleName + " " + (e.message ?: "")
            }
        }.start()
    }

    private fun onEngineLine(m: String) {
        if (m == "uciok") {
            engineReady = true
            sendCmd("setoption name Threads value " + max(1, Runtime.getRuntime().availableProcessors() / 2))
            sendCmd("setoption name Hash value 64")
            sendCmd("isready")
            say(if (boardRect == null) "Naye game ki start position dikhte hi app khud seekh legi" else "Tayyar")
        } else if (m.startsWith("info") && m.contains(" score ")) {
            val c = Regex("score cp (-?\\d+)").find(m)
            val t = Regex("score mate (-?\\d+)").find(m)
            if (c != null) lastScore = "cp " + c.groupValues[1]
            else if (t != null) lastScore = "mate " + t.groupValues[1]
        } else if (m.startsWith("bestmove")) {
            val cb = engineCb
            engineCb = null
            val parts = m.split(" ")
            val mv = if (parts.size > 1) parts[1] else null
            cb?.invoke(mv, lastScore)
        }
    }

    // ---------- UI ----------
    private fun overlayParams(touchable: Boolean): WindowManager.LayoutParams {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            f, PixelFormat.TRANSLUCENT
        )
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.gravity = Gravity.TOP or Gravity.START
        return lp
    }

    private fun mkBtn(label: String, action: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 12f
        b.isAllCaps = false
        b.minHeight = 0
        b.minimumHeight = 0
        b.setPadding(dp(8), dp(4), dp(8), dp(4))
        b.setOnClickListener { action() }
        return b
    }

    private fun modeName(m: Int): String = when (m) { 1 -> "White"; 2 -> "Black"; else -> "Auto" }

    private fun buildPanel() {
        val av = ArrowView()
        arrowView = av
        wm.addView(av, overlayParams(false))

        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(0xCC202020.toInt())
        panel.setPadding(dp(6), dp(6), dp(6), dp(6))

        val header = TextView(this)
        header.text = "≡ Chess (drag)"
        header.setTextColor(0xFFFFFFFF.toInt())
        header.textSize = 12f
        panel.addView(header)

        panel.addView(mkBtn("🎯 Best move") { analyze() })
        sideBtn = mkBtn("") { sideMode = (sideMode + 1) % 3; updateBtns() }
        turnBtn = mkBtn("") { turnMode = (turnMode + 1) % 3; updateBtns() }
        speedBtn = mkBtn("") { speedMode = (speedMode + 1) % 3; updateBtns() }
        updateBtns()
        panel.addView(sideBtn)
        panel.addView(turnBtn)
        panel.addView(speedBtn)
        panel.addView(mkBtn("Saaf") { arrowView?.show = false; arrowView?.invalidate() })
        panel.addView(mkBtn("✕ Band") { stopSelf() })

        status = TextView(this)
        status.setTextColor(0xFFFFFFFF.toInt())
        status.textSize = 11f
        status.maxWidth = dp(150)
        status.text = if (boardRect == null) "Naye game ki start position dikhte hi app khud seekh legi" else "Engine load ho raha hai..."
        panel.addView(status)

        fenView = TextView(this)
        fenView.setTextColor(0xFFAAAAAA.toInt())
        fenView.textSize = 8f
        fenView.maxWidth = dp(150)
        panel.addView(fenView)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = dp(8)
        lp.y = dp(120)

        header.setOnTouchListener(object : View.OnTouchListener {
            var ox = 0
            var oy = 0
            var tx = 0f
            var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { ox = lp.x; oy = lp.y; tx = e.rawX; ty = e.rawY }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = ox + (e.rawX - tx).toInt()
                        lp.y = oy + (e.rawY - ty).toInt()
                        wm.updateViewLayout(panel, lp)
                    }
                }
                return true
            }
        })
        wm.addView(panel, lp)
    }

    private fun updateBtns() {
        sideBtn.text = "Neeche: " + modeName(sideMode)
        turnBtn.text = "Chaal: " + modeName(turnMode)
        speedBtn.text = "Speed: " + (if (speedMode == 0) "Tez" else if (speedMode == 1) "Normal" else "Mazboot")
    }

    private fun say(s: String) { ui.post { status.text = s } }

    private fun setUiVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.INVISIBLE
        panel.visibility = vis
        arrowView?.visibility = vis
    }

    inner class ArrowView : View(this@OverlayService) {
        var fx = 0f
        var fy = 0f
        var tx = 0f
        var ty = 0f
        var sq = 100f
        var show = false
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(c: Canvas) {
            if (!show) return
            val dx = tx - fx
            val dy = ty - fy
            val len = sqrt(dx * dx + dy * dy)
            if (len < 1f) return
            val ux = dx / len
            val uy = dy / len
            val head = sq * 0.38f
            p.color = 0xDDE8590C.toInt()
            p.style = Paint.Style.STROKE
            p.strokeWidth = sq * 0.16f
            p.strokeCap = Paint.Cap.ROUND
            c.drawLine(fx, fy, tx - ux * head * 0.8f, ty - uy * head * 0.8f, p)
            p.style = Paint.Style.FILL
            val path = Path()
            path.moveTo(tx, ty)
            path.lineTo(tx - ux * head - uy * head * 0.5f, ty - uy * head + ux * head * 0.5f)
            path.lineTo(tx - ux * head + uy * head * 0.5f, ty - uy * head - ux * head * 0.5f)
            path.close()
            c.drawPath(path, p)
        }
    }

    inner class SelectView(val onDone: (Rect) -> Unit) : View(this@OverlayService) {
        var x0 = 0f
        var y0 = 0f
        var x1 = 0f
        var y1 = 0f
        var dragging = false
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        fun rect(): Rect {
            val side = max(abs(x1 - x0), abs(y1 - y0))
            val l = if (x1 >= x0) x0 else x0 - side
            val t = if (y1 >= y0) y0 else y0 - side
            return Rect(l.toInt(), t.toInt(), (l + side).toInt(), (t + side).toInt())
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; x1 = x0; y1 = y0; dragging = true }
                MotionEvent.ACTION_MOVE -> { x1 = e.rawX; y1 = e.rawY }
                MotionEvent.ACTION_UP -> { x1 = e.rawX; y1 = e.rawY; dragging = false; val r = rect(); ui.post { onDone(r) } }
            }
            invalidate()
            return true
        }

        override fun onDraw(c: Canvas) {
            c.drawColor(0x55000000)
            p.style = Paint.Style.FILL
            p.color = 0xFFFFFFFF.toInt()
            p.textSize = dp(15).toFloat()
            c.drawText("Naye game ki START position: board ke upar-left", dp(16).toFloat(), dp(90).toFloat(), p)
            c.drawText("corner se neeche-right corner tak drag karein", dp(16).toFloat(), dp(112).toFloat(), p)
            if (dragging) {
                val r = rect()
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(2).toFloat()
                p.color = 0xFFFF3B30.toInt()
                c.drawRect(r, p)
                val s = r.width() / 8f
                p.strokeWidth = 1f
                for (i in 1..7) {
                    c.drawLine(r.left + i * s, r.top.toFloat(), r.left + i * s, r.bottom.toFloat(), p)
                    c.drawLine(r.left.toFloat(), r.top + i * s, r.right.toFloat(), r.top + i * s, p)
                }
            }
        }
    }

    // ---------- Setup ----------
    private fun startSelect() {
        if (selectView != null) return
        val sv = SelectView { r -> onSelected(r) }
        selectView = sv
        wm.addView(sv, overlayParams(true))
    }

    private fun removeSelect() {
        selectView?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        selectView = null
    }

    private fun onSelected(r: Rect) {
        removeSelect()
        if (r.width() < dp(100)) { say("Board bohot chhota select hua"); return }
        setUiVisible(false)
        ui.postDelayed({
            val bmp = grabBitmap()
            setUiVisible(true)
            if (bmp == null) {
                say("Screenshot nahi mila, dobara try karein")
            } else {
                say("Setup ho raha hai...")
                Thread { calibrate(bmp, r) }.start()
            }
        }, 500)
    }

    private fun grabBitmap(): Bitmap? {
        val img = synchronized(lock) { latest } ?: return null
        return try {
            val p = img.planes[0]
            val buf = p.buffer
            buf.rewind()
            val rowPad = p.rowStride - p.pixelStride * sw
            val bmp = Bitmap.createBitmap(sw + rowPad / p.pixelStride, sh, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            Bitmap.createBitmap(bmp, 0, 0, sw, sh)
        } catch (e: Exception) { null }
    }

    // ---------- Vision ----------
    private fun boardPixels(bmp: Bitmap, r: Rect): IntArray {
        val l = r.left.coerceIn(0, bmp.width - 1)
        val t = r.top.coerceIn(0, bmp.height - 1)
        val side = min(min(r.width(), bmp.width - l), min(r.height(), bmp.height - t)).coerceAtLeast(8)
        val crop = Bitmap.createBitmap(bmp, l, t, side, side)
        val sc = Bitmap.createScaledBitmap(crop, 256, 256, true)
        val px = IntArray(256 * 256)
        sc.getPixels(px, 0, 256, 0, 0, 256, 256)
        return px
    }

    private fun grayOf(px: IntArray): FloatArray = FloatArray(256 * 256) {
        val p = px[it]
        0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
    }

    private fun bgColor(px: IntArray, row: Int, col: Int): IntArray {
        val rs = ArrayList<Int>()
        val gs = ArrayList<Int>()
        val bs = ArrayList<Int>()
        val x0 = col * 32
        val y0 = row * 32
        for (y in 0 until 32) for (x in 0 until 32) {
            if (x < 3 || y < 3 || x > 28 || y > 28) {
                val p = px[(y0 + y) * 256 + x0 + x]
                rs.add((p shr 16) and 255)
                gs.add((p shr 8) and 255)
                bs.add(p and 255)
            }
        }
        rs.sort(); gs.sort(); bs.sort()
        val m = rs.size / 2
        return intArrayOf(rs[m], gs[m], bs[m])
    }

    private fun medianOf(a: ArrayList<Int>): Int {
        a.sort()
        return a[a.size / 2]
    }

    private fun featOf(g: FloatArray, row: Int, col: Int): Feat {
        val x0 = col * 32
        val y0 = row * 32
        val ring = ArrayList<Float>()
        for (y in 0 until 32) for (x in 0 until 32) {
            if (x < 3 || y < 3 || x > 28 || y > 28) ring.add(g[(y0 + y) * 256 + x0 + x])
        }
        ring.sort()
        val bgG = ring[ring.size / 2]
        val pooled = FloatArray(144)
        var ink = 0
        for (y in 4..27) for (x in 4..27) {
            val i = (y0 + y) * 256 + x0 + x
            val gx = g[i + 1] - g[i - 1]
            val gy = g[i + 256] - g[i - 256]
            if (abs(gx) + abs(gy) >= 50f) pooled[((y - 4) / 2) * 12 + (x - 4) / 2] += 0.25f
            if (g[i] < min(bgG - 40f, 110f)) ink++
        }
        val v = FloatArray(144)
        for (i in 0 until 12) for (j in 0 until 12) {
            var s = 0f
            var n = 0
            for (a in -1..1) for (b in -1..1) {
                val ii = i + a
                val jj = j + b
                if (ii in 0..11 && jj in 0..11) { s += pooled[ii * 12 + jj]; n++ }
            }
            v[i * 12 + j] = s / n
        }
        return Feat(v, ink / 576f)
    }

    private fun startIdx(file: Int, rank: Int): Int {
        val order = "rnbqkbnr"
        val types = "pnbrqk"
        return when (rank) {
            2 -> 0
            7 -> 6
            1 -> types.indexOf(order[file])
            8 -> 6 + types.indexOf(order[file])
            else -> -1
        }
    }

    private fun dist3(r: Int, g: Int, b: Int, c: IntArray): Int = abs(r - c[0]) + abs(g - c[1]) + abs(b - c[2])

    private fun longestRun(a: IntArray, frac: Float): IntArray? {
        val mx = a.maxOrNull() ?: return null
        if (mx < 10) return null
        val thr = mx * frac
        var bestS = 0
        var bestE = -1
        var s = -1
        var last = -1
        for (i in a.indices) {
            if (a[i] >= thr) {
                if (s == -1) {
                    s = i
                } else if (i - last > 12) {
                    if (last - s > bestE - bestS) { bestS = s; bestE = last }
                    s = i
                }
                last = i
            }
        }
        if (s != -1 && last - s > bestE - bestS) { bestS = s; bestE = last }
        return if (bestE < 0) null else intArrayOf(bestS, bestE)
    }

    // Finds the board automatically using the two square colors learned at Setup.
    private fun autoRect(bmp: Bitmap): Rect? {
        if (!hasColors) return null
        val sc = 2
        val w = bmp.width / sc
        val h = bmp.height / sc
        val small = Bitmap.createScaledBitmap(bmp, w, h, false)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val m = BooleanArray(w * h)
        val rows = IntArray(h)
        for (y in 0 until h) for (x in 0 until w) {
            val p = px[y * w + x]
            val r = (p shr 16) and 255
            val g = (p shr 8) and 255
            val b = p and 255
            if (dist3(r, g, b, lightC) < 40 || dist3(r, g, b, darkC) < 40) {
                m[y * w + x] = true
                rows[y]++
            }
        }
        val rr = longestRun(rows, 0.25f) ?: return null
        val cols = IntArray(w)
        for (y in rr[0]..rr[1]) for (x in 0 until w) if (m[y * w + x]) cols[x]++
        val cr = longestRun(cols, 0.25f) ?: return null
        val bw = (cr[1] - cr[0] + 1) * sc
        val bh = (rr[1] - rr[0] + 1) * sc
        if (bw < dp(150) || bh < dp(150)) return null
        val ratio = max(bw, bh).toFloat() / min(bw, bh).toFloat()
        if (ratio > 1.2f) return null
        val side = min(bw, bh)
        val l = cr[0] * sc
        val t = rr[0] * sc
        return Rect(l, t, l + side, t + side)
    }

    // Finds the board with no prior knowledge: looks for the 9 evenly spaced grid lines.
    private fun combRect(bmp: Bitmap): Rect? {
        val sc = 2
        val w = bmp.width / sc
        val h = bmp.height / sc
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val gr = FloatArray(w * h) {
            val p = px[it]
            0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
        }
        val pc = FloatArray(w)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val d = abs(gr[y * w + x + 1] - gr[y * w + x - 1])
            if (d > 20f) pc[x] += d
        }
        val ps = FloatArray(w) { max(pc[max(0, it - 1)], max(pc[it], pc[min(w - 1, it + 1)])) }
        var bestScore = 0f
        var bs = 0f
        var bx = 0
        var s = w / 16f
        while (s <= w / 8f + 0.01f) {
            val span = (8 * s).toInt()
            for (x0 in 0..(w - span - 1)) {
                var tot = 0f
                for (k in 0..8) tot += ps[min(w - 1, (x0 + k * s).toInt())]
                if (tot > bestScore) { bestScore = tot; bs = s; bx = x0 }
            }
            s += 0.5f
        }
        if (bs == 0f) return null
        val span = (8 * bs).toInt()
        val xEnd = min(w - 1, bx + span)
        val pr = FloatArray(h)
        for (y in 1 until h - 1) for (x in bx..xEnd) {
            val d = abs(gr[(y + 1) * w + x] - gr[(y - 1) * w + x])
            if (d > 20f) pr[y] += d
        }
        val pr2 = FloatArray(h) { max(pr[max(0, it - 1)], max(pr[it], pr[min(h - 1, it + 1)])) }
        var bestY = 0f
        var by = 0
        for (y0 in 0..(h - span - 1)) {
            var tot = 0f
            for (k in 0..8) tot += pr2[min(h - 1, (y0 + k * bs).toInt())]
            if (tot > bestY) { bestY = tot; by = y0 }
        }
        if (bestY == 0f) return null
        return Rect(bx * sc, by * sc, (bx + span) * sc, (by + span) * sc)
    }

    // While the app has not learned the pieces yet, it quietly watches for a start position.
    private val watchRun = object : Runnable {
        override fun run() {
            if (templates.any { it == null } && !watchBusy) {
                watchBusy = true
                setUiVisible(false)
                ui.postDelayed({
                    val bmp = grabBitmap()
                    setUiVisible(true)
                    if (bmp == null) {
                        watchBusy = false
                    } else {
                        Thread {
                            try { tryLearn(bmp) } finally { watchBusy = false }
                        }.start()
                    }
                }, 250)
            }
            ui.postDelayed(this, 2500)
        }
    }

    private fun tryLearn(bmp: Bitmap) {
        val cands = ArrayList<Rect>()
        combRect(bmp)?.let { cands.add(it) }
        for (c in cands) {
            if (learn(bmp, c, false)) {
                savePrefs()
                say("Pieces seekh liye ✅ Ab kisi bhi position par Best move dabayein")
                return
            }
        }
    }

    private fun closeTo(a: Rect, b: Rect): Boolean {
        val tol = b.width() * 0.15f
        return abs(a.left - b.left) < tol && abs(a.top - b.top) < tol && abs(a.width() - b.width()) < tol
    }

    private fun learn(bmp: Bitmap, r: Rect, verbose: Boolean): Boolean {
        val px = boardPixels(bmp, r)
        val g = grayOf(px)
        val feats = Array(8) { row -> Array(8) { col -> featOf(g, row, col) } }
        var topInk = 0f
        var botInk = 0f
        for (c in 0..7) {
            topInk += feats[0][c].ink + feats[1][c].ink
            botInk += feats[6][c].ink + feats[7][c].ink
        }
        val wb = botInk <= topInk
        val sum = Array(12) { FloatArray(144) }
        val cnt = IntArray(12)
        val inkSum = FloatArray(4)
        val inkN = IntArray(4)
        var minOcc = 1e9f
        var maxEmp = 0f
        val lr = ArrayList<Int>(); val lg = ArrayList<Int>(); val lb = ArrayList<Int>()
        val dr = ArrayList<Int>(); val dg = ArrayList<Int>(); val db = ArrayList<Int>()
        for (row in 0..7) for (col in 0..7) {
            val file = if (wb) col else 7 - col
            val rank = if (wb) 8 - row else row + 1
            val f = feats[row][col]
            val idx = startIdx(file, rank)
            if (idx >= 0) {
                for (q in 0 until 144) sum[idx][q] += f.v[q]
                cnt[idx]++
                inkSum[(idx / 6) * 2 + (row + col) % 2] += f.ink
                inkN[(idx / 6) * 2 + (row + col) % 2]++
                minOcc = min(minOcc, f.score)
            } else if (rank in 3..6) {
                maxEmp = max(maxEmp, f.score)
            }
            val bc = bgColor(px, row, col)
            if ((row + col) % 2 == 1) { dr.add(bc[0]); dg.add(bc[1]); db.add(bc[2]) }
            else { lr.add(bc[0]); lg.add(bc[1]); lb.add(bc[2]) }
        }
        if (minOcc < 2f || minOcc < maxEmp * 1.3f) {
            if (verbose) say("Setup fail: yeh START position nahi lagti, ya board ka area galat select hua")
            return false
        }
        val newInk = floatArrayOf(0f, 0f)
        for (par in 0..1) {
            val wMean = inkSum[par] / max(1, inkN[par])
            val bMean = inkSum[2 + par] / max(1, inkN[2 + par])
            if (bMean < wMean + 0.01f) {
                if (verbose) say("Setup fail: white aur black pieces alag nahi pehchane")
                return false
            }
            newInk[par] = (wMean + bMean) / 2f
        }
        for (k in 0 until 12) {
            val t = FloatArray(144)
            for (q in 0 until 144) t[q] = sum[k][q] / cnt[k]
            templates[k] = t
        }
        occThr = (minOcc + maxEmp) / 2f
        inkThr = newInk
        lightC = intArrayOf(medianOf(lr), medianOf(lg), medianOf(lb))
        darkC = intArrayOf(medianOf(dr), medianOf(dg), medianOf(db))
        hasColors = true
        boardRect = r
        return true
    }

    private fun calibrate(bmp: Bitmap, r: Rect) {
        if (!learn(bmp, r, true)) return
        val ar = autoRect(bmp)
        if (ar != null && closeTo(ar, r)) learn(bmp, ar, true)
        savePrefs()
        say("Setup ho gaya ✅ Ab kisi bhi position par chalega")
    }

    private fun savePrefs() {
        val r = boardRect ?: return
        val sb = StringBuilder()
        sb.append(occThr).append('|').append(inkThr[0]).append(',').append(inkThr[1]).append('|')
        sb.append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom).append('|')
        sb.append(templates.joinToString(";") { t -> t!!.joinToString(",") }).append('|')
        sb.append(lightC.joinToString(",")).append(',').append(darkC.joinToString(","))
        prefs.edit().putString("cal3", sb.toString()).apply()
    }

    private fun loadPrefs() {
        val s = prefs.getString("cal3", null) ?: return
        try {
            val parts = s.split("|")
            occThr = parts[0].toFloat()
            val it2 = parts[1].split(",").map { it.toFloat() }
            inkThr = floatArrayOf(it2[0], it2[1])
            val rr = parts[2].split(",").map { it.toInt() }
            val tl = parts[3].split(";")
            for (k in 0 until 12) templates[k] = tl[k].split(",").map { it.toFloat() }.toFloatArray()
            val cc = parts[4].split(",").map { it.toInt() }
            lightC = intArrayOf(cc[0], cc[1], cc[2])
            darkC = intArrayOf(cc[3], cc[4], cc[5])
            hasColors = true
            boardRect = Rect(rr[0], rr[1], rr[2], rr[3])
        } catch (e: Exception) {
            boardRect = null
            hasColors = false
        }
    }

    // ---------- Analyze ----------
    private fun analyze() {
        setUiVisible(false)
        ui.postDelayed({
            val bmp = grabBitmap()
            setUiVisible(true)
            arrowView?.show = false
            arrowView?.invalidate()
            if (bmp == null) {
                say("Screenshot nahi mila")
            } else {
                say("Board dekh raha hoon...")
                Thread { detectAndAsk(bmp) }.start()
            }
        }, 300)
    }

    private fun attacked(b: Array<CharArray>, kr: Int, kf: Int, byWhite: Boolean): Boolean {
        fun at(r: Int, f: Int): Char = if (r in 0..7 && f in 0..7) b[r][f] else ' '
        val pn = if (byWhite) 'P' else 'p'
        val kn = if (byWhite) 'N' else 'n'
        val bi = if (byWhite) 'B' else 'b'
        val ro = if (byWhite) 'R' else 'r'
        val qu = if (byWhite) 'Q' else 'q'
        val ki = if (byWhite) 'K' else 'k'
        val pr = if (byWhite) kr - 1 else kr + 1
        if (at(pr, kf - 1) == pn || at(pr, kf + 1) == pn) return true
        val kd = intArrayOf(1, 2, -1, -2)
        for (a in kd) for (c in kd) {
            if (abs(a) != abs(c) && at(kr + a, kf + c) == kn) return true
        }
        for (a in -1..1) for (c in -1..1) {
            if ((a != 0 || c != 0) && at(kr + a, kf + c) == ki) return true
        }
        val dirs = arrayOf(
            intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
            intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
        )
        for ((di, d) in dirs.withIndex()) {
            var r = kr + d[0]
            var f = kf + d[1]
            while (r in 0..7 && f in 0..7) {
                val ch = b[r][f]
                if (ch != ' ') {
                    val straight = di < 4
                    if (ch == qu || (straight && ch == ro) || (!straight && ch == bi)) return true
                    break
                }
                r += d[0]
                f += d[1]
            }
        }
        return false
    }

    private fun detectAndAsk(bmp: Bitmap) {
        val cands = ArrayList<Rect>()
        autoRect(bmp)?.let { cands.add(it) }
        combRect(bmp)?.let { cands.add(it) }
        boardRect?.let { cands.add(it) }
        if (cands.isEmpty()) { say("Board nahi mila. Chess board wali screen kholein."); return }
        var r = cands[0]
        var learned = false
        for (c in cands) {
            if (learn(bmp, c, false)) { r = c; learned = true; break }
        }
        if (learned) savePrefs()
        if (templates.any { it == null }) {
            say("Pehli baar: naye game ki START position (pehli chaal se pehle) par Best move dabayein. App khud seekh legi.")
            return
        }
        if (learned) say("Pieces seekh liye ✅")
        val px = boardPixels(bmp, r)
        val g = grayOf(px)
        val grid = Array(8) { IntArray(8) { -1 } }
        val hl = Array(8) { BooleanArray(8) }
        for (row in 0..7) for (col in 0..7) {
            val f = featOf(g, row, col)
            val bc = bgColor(px, row, col)
            val exp = if ((row + col) % 2 == 1) darkC else lightC
            if (dist3(bc[0], bc[1], bc[2], exp) > 45) hl[row][col] = true
            if (f.score < occThr) continue
            val color = if (f.ink >= inkThr[(row + col) % 2]) 1 else 0
            var best = 0
            var bd = Float.MAX_VALUE
            for (t in 0 until 6) {
                val tp = templates[color * 6 + t]!!
                var d = 0f
                for (q in 0 until 144) d += abs(tp[q] - f.v[q])
                if (d < bd) { bd = d; best = t }
            }
            grid[row][col] = color * 6 + best
        }

        // orientation
        val wb: Boolean = when (sideMode) {
            1 -> true
            2 -> false
            else -> {
                var ws = 0f; var wn = 0; var bs = 0f; var bn = 0
                for (row in 0..7) for (col in 0..7) {
                    val i = grid[row][col]
                    if (i >= 0) { if (i < 6) { ws += row; wn++ } else { bs += row; bn++ } }
                }
                if (wn == 0 || bn == 0) true else (ws / wn) > (bs / bn)
            }
        }

        val board = Array(8) { CharArray(8) { ' ' } }
        var wk = 0
        var bk = 0
        var wkr = 0; var wkf = 0; var bkr = 0; var bkf = 0
        var wCnt = 0
        var bCnt = 0
        var wMover = 0
        var bMover = 0
        for (row in 0..7) for (col in 0..7) {
            val i = grid[row][col]
            val file = if (wb) col else 7 - col
            val rank = if (wb) 8 - row else row + 1
            if (i >= 0) {
                val ch = "pnbrqk"[i % 6]
                val white = i < 6
                board[rank - 1][file] = if (white) ch.uppercaseChar() else ch
                if (white) wCnt++ else bCnt++
                if (ch == 'k') {
                    if (white) { wk++; wkr = rank - 1; wkf = file } else { bk++; bkr = rank - 1; bkf = file }
                }
                if (hl[row][col]) { if (white) wMover++ else bMover++ }
            }
        }
        if (wk != 1 || bk != 1) {
            say("Board sahi detect nahi hua (king $wk/$bk). Setup dobara karein.")
            return
        }
        for (f in 0..7) {
            if (board[0][f] == 'P' || board[0][f] == 'p' || board[7][f] == 'P' || board[7][f] == 'p') {
                say("Detect galat (pawn aakhri line par). Neeche: White/Black manually chunein.")
                return
            }
        }

        // whose turn
        val wCheck = attacked(board, wkr, wkf, false)
        val bCheck = attacked(board, bkr, bkf, true)
        if (wCheck && bCheck) { say("Detect galat (dono kings check mein)"); return }
        val turn: Char = when {
            turnMode == 1 -> 'w'
            turnMode == 2 -> 'b'
            wCheck -> 'w'
            bCheck -> 'b'
            wMover > 0 && bMover == 0 -> 'b'
            bMover > 0 && wMover == 0 -> 'w'
            else -> if (wb) 'w' else 'b'
        }
        val fen = makeFen(board, turn)
        ui.post { fenView.text = fen; solve(fen, turn, wb, r) }
    }

    private fun solve(fen: String, turn: Char, wb: Boolean, r: Rect) {
        say("Engine soch raha hai...")
        if (engineReady && proc != null) {
            val tok = Any()
            var live: Any? = tok
            engineCb = { mv, sc ->
                if (live === tok) {
                    live = null
                    if (mv != null && mv.length >= 4 && mv != "(none)") showResult(mv, sc, turn, wb, r)
                    else say("Koi chaal nahi mili (checkmate/stalemate ya board galat detect)")
                }
            }
            lastScore = ""
            val mt = if (speedMode == 0) 400 else if (speedMode == 1) 1000 else 3000
            sendCmd("stop")
            sendCmd("position fen $fen")
            sendCmd("go movetime $mt")
            ui.postDelayed({
                if (live === tok) {
                    live = null
                    engineCb = null
                    apiSolve(fen, turn, wb, r)
                }
            }, 10000L)
        } else {
            apiSolve(fen, turn, wb, r)
        }
    }

    private fun apiSolve(fen: String, turn: Char, wb: Boolean, r: Rect) {
        Thread {
            val mv = askEngine(fen)
            if (mv == null) say("Engine fail: $engineErr | $apiErr")
            else ui.post { showResult(mv, "", turn, wb, r) }
        }.start()
    }

    private fun evalText(sc: String, turn: Char): String {
        val sign = if (turn == 'w') 1 else -1
        val p = sc.split(" ")
        if (p.size < 2) return ""
        val v = p[1].toIntOrNull() ?: return ""
        return if (p[0] == "cp") String.format("%+.1f", sign * v / 100f) else "M" + (sign * v)
    }

    private fun showResult(mv: String, sc: String, turn: Char, wb: Boolean, r: Rect) {
        val av = arrowView ?: return
        val from = mv.substring(0, 2)
        val to = mv.substring(2, 4)
        val s = r.width() / 8f
        val a = center(r, from, s, wb)
        val b = center(r, to, s, wb)
        av.fx = a.first
        av.fy = a.second
        av.tx = b.first
        av.ty = b.second
        av.sq = s
        av.show = true
        av.invalidate()
        val who = if (turn == 'w') "White" else "Black"
        val ev = evalText(sc, turn)
        status.text = "$who ki chaal: $from->$to" + (if (ev.isNotEmpty()) "  (eval $ev)" else "")
    }

    private fun center(r: Rect, sq: String, s: Float, wb: Boolean): Pair<Float, Float> {
        val file = sq[0] - 'a'
        val rank = sq[1] - '0'
        val col = if (wb) file else 7 - file
        val row = if (wb) 8 - rank else rank - 1
        return Pair(r.left + (col + 0.5f) * s, r.top + (row + 0.5f) * s)
    }

    private fun makeFen(b: Array<CharArray>, turn: Char): String {
        val sb = StringBuilder()
        for (rank in 8 downTo 1) {
            var empty = 0
            for (file in 0..7) {
                val c = b[rank - 1][file]
                if (c == ' ') empty++ else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(c)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 1) sb.append('/')
        }
        var cs = ""
        if (b[0][4] == 'K') {
            if (b[0][7] == 'R') cs += "K"
            if (b[0][0] == 'R') cs += "Q"
        }
        if (b[7][4] == 'k') {
            if (b[7][7] == 'r') cs += "k"
            if (b[7][0] == 'r') cs += "q"
        }
        if (cs.isEmpty()) cs = "-"
        return "$sb $turn $cs - 0 1"
    }

    private fun httpGet(u: String): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream).bufferedReader().readText()
        if (code !in 200..299) throw RuntimeException("HTTP $code")
        return txt
    }

    // Backup only: online engines if the offline one is not available.
    private fun askEngine(fen: String): String? {
        apiErr = ""
        try {
            val u = "https://stockfish.online/api/s/v2.php?depth=12&fen=" + URLEncoder.encode(fen, "UTF-8")
            val j = JSONObject(httpGet(u))
            val bm = j.optString("bestmove", "")
            val parts = bm.split(" ")
            if (parts.size > 1 && parts[1].length >= 4) return parts[1]
            if (bm.length >= 4 && !bm.contains(" ")) return bm
            apiErr = "A:" + txtCut(j.toString())
        } catch (e: Exception) { apiErr = "A:" + (e.message ?: e.javaClass.simpleName) }
        try {
            val u = "https://lichess.org/api/cloud-eval?multiPv=1&fen=" + URLEncoder.encode(fen, "UTF-8")
            val moves = JSONObject(httpGet(u)).getJSONArray("pvs").getJSONObject(0).getString("moves")
            return moves.split(" ")[0]
        } catch (e: Exception) { apiErr += " L:" + (e.message ?: e.javaClass.simpleName) }
        return null
    }

    private fun txtCut(t: String): String = if (t.length > 60) t.substring(0, 60) else t

    override fun onDestroy() {
        try { removeSelect() } catch (e: Exception) { }
        try { wm.removeView(panel) } catch (e: Exception) { }
        try { arrowView?.let { wm.removeView(it) } } catch (e: Exception) { }
        try { proc?.destroy() } catch (e: Exception) { }
        synchronized(lock) { latest?.close(); latest = null }
        vdisplay?.release()
        reader?.close()
        projection?.stop()
        super.onDestroy()
    }
}
