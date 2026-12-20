package com.paco.kindleremote.watch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.wear.ambient.AmbientLifecycleObserver

/**
 * Tap the right side (or turn the bezel clockwise) for the next page,
 * the left side (or counter-clockwise) for the previous one.
 */
class WatchActivity : ComponentActivity() {

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private lateinit var status: TextView
    private lateinit var buttons: View
    private var lastBezelTurn = 0L

    // Stays on this screen (dimmed) when the watch sleeps instead of falling back to the watch face.
    private val ambient = AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            buttons.visibility = View.INVISIBLE
        }
        override fun onExitAmbient() {
            buttons.visibility = View.VISIBLE
        }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watch)
        lifecycle.addObserver(ambient)
        status = findViewById(R.id.status)
        buttons = findViewById(R.id.buttons)
        findViewById<View>(R.id.next).setOnClickListener { WatchService.nextPage() }
        findViewById<View>(R.id.back).setOnClickListener { WatchService.previousPage() }

        if (hasPermissions()) start() else requestPermissions(permissions, 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, perms, results)
        if (hasPermissions()) start() else show("Bluetooth permission is needed")
    }

    private fun start() = startForegroundService(Intent(this, WatchService::class.java))

    override fun onResume() {
        super.onResume()
        WatchService.statusListener = { s -> runOnUiThread { show(s) } }
        show(WatchService.status)
    }

    override fun onPause() {
        WatchService.statusListener = null
        super.onPause()
    }

    override fun onDestroy() {
        // Swiping the app away ends the remote.
        if (isFinishing) stopService(Intent(this, WatchService::class.java))
        super.onDestroy()
    }

    // Rotating bezel (Watch6 Classic) or touch bezel (Watch6).
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val now = System.currentTimeMillis()
            val delta = ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (delta != 0f && now - lastBezelTurn > 300) {
                lastBezelTurn = now
                if (delta < 0) WatchService.nextPage() else WatchService.previousPage()
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun show(s: String) {
        status.text = if (s == WatchService.CONNECTED) "Connected" else s
        status.setTextColor(getColor(if (s == WatchService.CONNECTED) R.color.amber else R.color.paper))
    }

    private fun hasPermissions() = permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}
