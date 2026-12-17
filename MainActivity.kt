package com.chessoverlay.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val reqCapture = 42

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad, pad, pad)

        val info = TextView(this)
        info.textSize = 15f
        info.text = "Chess Helper (sirf practice / bots / apni games ke liye)\n\n" +
            "1. Pehle overlay permission dein.\n" +
            "2. Phir Start dabayein aur screen capture allow karein.\n" +
            "3. Chess app kholein aur naya game shuru karein. Jab start position screen par ho, app khud pieces seekh leti hai (koi setup nahi).\n" +
            "4. Uske baad kisi bhi position par Best move dabayein. Board, kis ki baari hai aur arrow sab khud hota hai.\n\n" +
            "Agar kabhi galat detect ho to panel ke Neeche / Chaal buttons se White ya Black manually chunein."
        root.addView(info)

        root.addView(makeBtn("1. Overlay permission") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(makeBtn("2. Start") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Pehle overlay permission dein", Toast.LENGTH_LONG).show()
            } else {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
            }
        })
        root.addView(makeBtn("Band karein") {
            stopService(Intent(this, OverlayService::class.java))
        })

        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)
    }

    private fun makeBtn(label: String, action: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setOnClickListener { action() }
        return b
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, OverlayService::class.java)
            i.putExtra("code", resultCode)
            i.putExtra("data", data)
            startForegroundService(i)
            Toast.makeText(this, "Chalu ho gaya. Ab chess app kholein.", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        }
    }
}
