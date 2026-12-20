package com.paco.kindleremote.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import jp.kshoji.blehid.KindleClickPeripheral

/** Keeps the watch acting as a Kindle remote while the app is in the background or the screen is off. */
class WatchService : Service() {

    private var remote: KindleClickPeripheral? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        try {
            remote = KindleClickPeripheral(this).apply {
                setDeviceName("Page Turner Watch")
                setConnectionStateCallback { updateStatus() }
                setSubscriptionCallback { updateStatus() }
                setAdvertiseStateCallback { failure ->
                    if (failure == null) updateStatus() else setStatus("Watch can't broadcast to the Kindle ($failure)")
                }
                startAdvertising()
            }
            // Stays on this until the watch is actually visible to the Kindle.
            setStatus("Starting Bluetooth…")
        } catch (e: UnsupportedOperationException) {
            setStatus("Bluetooth is off, or this watch can't act as a remote")
        }
    }

    private fun updateStatus() {
        val r = remote ?: return
        val handles = r.gattHandles
        setStatus(when {
            // A Kindle stores these positions in 8 bits; Android raises them each time the remote restarts.
            handles != null && (handles[0] > 0xFF || handles[1] > 0xFF) ->
                "Turn the watch's Bluetooth off and on, then reopen"
            r.isConnected -> CONNECTED
            r.hasStaleLink() -> "Turn the Kindle's Bluetooth off and on"
            else -> WAITING
        })
    }

    private fun turn(forward: Boolean) {
        val r = remote
        if (r == null || !r.isConnected) {
            setStatus("Not connected")
            return
        }
        if (forward) r.pageNext() else r.pagePrevious()
        getSystemService(Vibrator::class.java)
            .vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
    }

    override fun onDestroy() {
        remote?.stopAdvertising()
        instance = null
        setStatus("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("remote", "Kindle remote", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, WatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "remote")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Page Turner is on")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CONNECTED = "Connected"
        private const val WAITING = "On the Kindle: Settings › Bluetooth › Pair new device"

        private var instance: WatchService? = null
        var status = "Stopped"
            private set
        var statusListener: ((String) -> Unit)? = null

        fun nextPage() = instance?.turn(true)
        fun previousPage() = instance?.turn(false)

        private fun setStatus(s: String) {
            status = s
            statusListener?.invoke(s)
        }
    }
}
