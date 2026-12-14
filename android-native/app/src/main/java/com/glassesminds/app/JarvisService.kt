package com.glassesminds.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The activity and the connected-device service share one GATT connection and one audio pipeline. */
class GlassesApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    val model get() = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[GlassesViewModel::class.java]
    var resumed: MainActivity? = null
    var locationServiceActive = false
    private var owners = 0
    fun attach() { owners++ }
    fun detach(changing: Boolean = false) {
        if (--owners == 0 && !changing && !model.wakeRequested) viewModelStore.clear()
    }
}

class JarvisService : Service() {
    private val app get() = application as GlassesApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app.attach()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis 后台问答", NotificationManager.IMPORTANCE_LOW))
        updateForeground()
        scope.launch {
            combine(app.model.ble.state, app.model.state) { ble, state ->
                when {
                    state.wakeActive -> state.working ?: "正在处理问题"
                    ble.wakeEnabled -> "等待唤醒 · 说 Jarvis 后提问"
                    else -> "正在更新唤醒状态…"
                }
            }.distinctUntilChanged().collect { notifications.notify(STATUS, status(it)) }
        }
    }

    private fun updateForeground() {
        val notice = status("等待唤醒 · 说 Jarvis 后提问")
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(STATUS, notice)
            app.locationServiceActive = true
            return
        }
        val ble = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (PhoneLocation.allowed(this) && LocationManagerCompat.isLocationEnabled(getSystemService(LocationManager::class.java))) {
            try {
                startForeground(STATUS, notice, ble or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                app.locationServiceActive = true
                return
            } catch (_: SecurityException) { /* Keep non-location Jarvis questions available. */ }
        }
        startForeground(STATUS, notice, ble)
        app.locationServiceActive = false
    }

    private fun status(message: String): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_glasses).setContentTitle("GlassesMinds · Jarvis")
        .setContentText(message).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE))
        .addAction(Notification.Action.Builder(null, "关闭唤醒", PendingIntent.getService(this, 1,
            Intent(this, JarvisService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build()).build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) app.model.setWake(false)
        if (intent?.action == REFRESH && app.model.wakeRequested) updateForeground()
        if (!app.model.wakeRequested) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        app.locationServiceActive = false
        scope.cancel()
        notifications.cancel(LAUNCH)
        if (app.model.wakeRequested) app.model.setWake(false)
        app.detach()
        super.onDestroy()
    }

    companion object {
        const val REFRESH = "com.glassesminds.app.REFRESH_LOCATION"
        private const val CHANNEL = "jarvis"
        private const val STATUS = 51
        private const val LAUNCH = 52
        private const val STOP = "com.glassesminds.app.STOP_WAKE"

        fun offerLaunch(context: Context, intent: Intent, name: String): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled() ||
                manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            manager.notify(LAUNCH, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_glasses).setContentTitle("点击打开$name")
                .setContentText("来自 Jarvis 的打开应用请求").setAutoCancel(true).setTimeoutAfter(60000)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(context, 2, intent, PendingIntent.FLAG_IMMUTABLE)).build())
            return true
        }
    }
}
