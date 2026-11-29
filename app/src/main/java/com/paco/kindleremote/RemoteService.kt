package com.paco.kindleremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.math.abs

/**
 * Keeps the Kindle connection alive in the background and listens for the
 * volume buttons through a media session, so page turns keep working when
 * the app isn't on screen.
 */
class RemoteService : Service(), SensorEventListener {

    private lateinit var remote: KindleRemote
    private lateinit var session: MediaSession
    private lateinit var sensors: SensorManager

    // Shake detection: two opposite jolts on the same axis within half a second.
    private var lastPeakAxis = -1
    private var lastPeakSign = 0f
    private var lastPeakTime = 0L
    private var lastShake = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        remote = KindleRemote(this, { setStatus(it) }, { addLog(it) })
        remote.start()

        session = MediaSession(this, "KindleRemote").apply {
            setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction < 0) turn(true) else if (direction > 0) turn(false)
                }
            })
            setPlaybackState(
                PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).build()
            )
            isActive = true
        }

        sensors = getSystemService(SensorManager::class.java)
        val accel = sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (accel != null) sensors.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun turn(forward: Boolean) {
        if (forward) remote.nextPage() else remote.previousPage()
        if (!remote.isConnected) return
        getSystemService(Vibrator::class.java)
            .vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        turnListener?.invoke(forward)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        var axis = 0
        for (i in 1..2) if (abs(v[i]) > abs(v[axis])) axis = i
        val a = v[axis]
        if (abs(a) < SHAKE_THRESHOLD) return

        val now = System.currentTimeMillis()
        val reversed = axis == lastPeakAxis && a * lastPeakSign < 0 && now - lastPeakTime < 500
        if (reversed && now - lastShake > 1000) {
            lastShake = now
            lastPeakAxis = -1
            turn(true)
            return
        }
        lastPeakAxis = axis
        lastPeakSign = a
        lastPeakTime = now
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        sensors.unregisterListener(this)
        session.release()
        remote.stop()
        instance = null
        setStatus("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("remote", "Kindle remote", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RemoteService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "remote")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Page Turner is on")
            .setContentText("Volume buttons or a gentle shake turn pages")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "stop"
        var instance: RemoteService? = null
            private set
        var status = "Stopped"
            private set
        var statusListener: ((String) -> Unit)? = null
        var turnListener: ((Boolean) -> Unit)? = null
        var logListener: ((String) -> Unit)? = null
        private val logLines = ArrayDeque<String>()
        val log get() = synchronized(logLines) { logLines.joinToString("\n") }

        // Recent Bluetooth events, shown in the app when you tap the card.
        private fun addLog(line: String) {
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            synchronized(logLines) {
                logLines.addLast("$time  $line")
                while (logLines.size > 40) logLines.removeFirst()
            }
            logListener?.invoke(log)
        }
        val connected get() = instance?.remote?.isConnected == true

        private const val SHAKE_THRESHOLD = 5f // m/s², enough for a gentle wrist flick

        fun nextPage() = instance?.turn(true)
        fun previousPage() = instance?.turn(false)

        private fun setStatus(s: String) {
            status = s
            statusListener?.invoke(s)
        }
    }
}
