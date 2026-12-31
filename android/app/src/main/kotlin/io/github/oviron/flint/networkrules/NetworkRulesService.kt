package io.github.oviron.flint.networkrules

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.oviron.flint.AppIconHelper
import io.github.oviron.flint.R
import io.github.oviron.flint.common.GlobalState
import io.github.oviron.flint.common.activeLaunchIntent
import io.github.oviron.flint.common.isPirateIconEnabled
import io.github.oviron.flint.common.lowImportanceChannel
import io.github.oviron.flint.common.startForegroundCompat

// Resident foreground service in the default (UI) process. Its whole job is to
// stay alive so NetworkRulesController keeps observing and deciding while the
// UI is killed and the VPN runs in :remote.
class NetworkRulesService : Service() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        toForeground()
        NetworkRulesController.start(this)
    }

    // Each start asks again: one from the open app may have what an earlier
    // one, from the background, was refused.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        toForeground()
        return START_STICKY
    }

    // Android refuses it to a start from the background (after a boot, over adb,
    // its own restart of the service) of an app that has no VPN consent yet. The
    // rules then act while the process lives; thrown on, it would take the app
    // down, and again at each restart.
    private fun toForeground() {
        try {
            startForegroundCompat(NOTIFICATION_ID, buildNotification())
        } catch (e: IllegalStateException) {
            GlobalState.log("network-rules: not in the foreground: $e")
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        NetworkRulesController.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        lowImportanceChannel(CHANNEL, getString(R.string.network_rules_channel))
        val open = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(AppIconHelper.statusIconRes(isPirateIconEnabled()))
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText(
                NetworkRulesController.heldStart?.let { getString(R.string.network_rules_held, it) }
                    ?: getString(R.string.network_rules_notification),
            )
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        open.setContentIntent(
            android.app.PendingIntent.getActivity(
                this,
                0,
                activeLaunchIntent(),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        return open.build()
    }

    companion object {
        const val CHANNEL = "FlintNetworkRules"
        const val NOTIFICATION_ID = 2

        @Volatile
        private var instance: NetworkRulesService? = null

        fun refreshNotification() {
            val service = instance ?: return
            val manager = service.getSystemService(NotificationManager::class.java) ?: return
            runCatching { manager.notify(NOTIFICATION_ID, service.buildNotification()) }
        }
    }
}
