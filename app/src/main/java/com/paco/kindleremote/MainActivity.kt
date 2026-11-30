package com.paco.kindleremote

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var toggle: TextView
    private lateinit var headline: TextView
    private lateinit var dot: View
    private lateinit var book: ImageView
    private lateinit var darkOverlay: View
    private val handler = Handler(Looper.getMainLooper())
    private val goDark = Runnable { setDark(true) }
    private var dark = false

    // Pressing the power button while dark turns the screen off; switch it straight back on, undimmed.
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!dark) return
            setDark(false)
            val pm = getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "KindleRemote:wake"
            ).acquire(1000)
        }
    }

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        darkOverlay = findViewById(R.id.dark)
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        statusText = findViewById(R.id.status)
        toggle = findViewById(R.id.toggle)
        headline = findViewById(R.id.headline)
        dot = findViewById(R.id.dot)
        book = findViewById(R.id.book)
        val logScroll = findViewById<View>(R.id.logScroll)
        findViewById<View>(R.id.card).setOnClickListener {
            logScroll.visibility = if (logScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.prev).setOnClickListener { RemoteService.previousPage() }
        findViewById<View>(R.id.next).setOnClickListener { RemoteService.nextPage() }
        toggle.setOnClickListener {
            if (RemoteService.instance != null) {
                stopService(Intent(this, RemoteService::class.java))
            } else if (hasPermissions()) {
                startForegroundService(Intent(this, RemoteService::class.java))
            } else {
                requestPermissions(permissions, 1)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        RemoteService.statusListener = { s -> runOnUiThread { show(s) } }
        RemoteService.turnListener = { forward -> runOnUiThread { nudgeBook(forward) } }
        val logView = findViewById<TextView>(R.id.log)
        logView.text = RemoteService.log
        RemoteService.logListener = { text -> runOnUiThread { logView.text = text } }
        show(RemoteService.status)
        restartDarkTimer()
    }

    override fun onPause() {
        RemoteService.statusListener = null
        RemoteService.turnListener = null
        RemoteService.logListener = null
        handler.removeCallbacks(goDark)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(screenOffReceiver)
        super.onDestroy()
    }

    // Any touch wakes the screen; the touch that wakes it doesn't press a button.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (dark) {
            if (ev.action == MotionEvent.ACTION_DOWN) setDark(false)
            return true
        }
        restartDarkTimer()
        return super.dispatchTouchEvent(ev)
    }

    // Only dim once the Kindle is connected, so pairing isn't interrupted.
    private fun restartDarkTimer() {
        handler.removeCallbacks(goDark)
        if (RemoteService.connected) handler.postDelayed(goDark, 10_000)
    }

    // Black overlay at minimum backlight. The app stays in the foreground, so the volume keys keep working.
    private fun setDark(on: Boolean) {
        dark = on
        darkOverlay.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (on) window.insetsController?.hide(WindowInsets.Type.systemBars())
        else {
            window.insetsController?.show(WindowInsets.Type.systemBars())
            restartDarkTimer()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        if (hasPermissions()) startForegroundService(Intent(this, RemoteService::class.java))
        else show("Bluetooth permission is required")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (RemoteService.instance == null) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (event.repeatCount == 0) RemoteService.nextPage()
            KeyEvent.KEYCODE_VOLUME_UP -> if (event.repeatCount == 0) RemoteService.previousPage()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (RemoteService.instance != null &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun show(s: String) {
        val running = RemoteService.instance != null
        val connected = RemoteService.connected
        toggle.text = if (running) "Stop" else "Start"
        headline.text = when {
            connected -> "Connected"
            running -> "Waiting for Kindle"
            else -> "Not running"
        }
        statusText.text = when {
            connected -> if (s == "Connected") "Ready to turn pages" else s
            running -> s
            else -> "Tap Start, then pair from your Kindle under Settings → Bluetooth"
        }
        if (!dark) restartDarkTimer()
        val color = getColor(if (connected) R.color.green else if (running) R.color.amber else R.color.muted)
        dot.backgroundTintList = ColorStateList.valueOf(color)
    }

    // Small slide of the book icon so you can see a page turn happened.
    private fun nudgeBook(forward: Boolean) {
        val dx = if (forward) 24f else -24f
        book.animate().cancel()
        book.translationX = 0f
        book.animate().translationX(dx).setDuration(90).withEndAction {
            book.animate().translationX(0f).setDuration(160).start()
        }.start()
    }

    private fun hasPermissions() = permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}
