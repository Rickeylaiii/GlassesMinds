package com.glassesminds.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal object PhoneLocation {
    val permissions = arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    fun allowed(context: Context) = permissions.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    suspend fun get(app: GlassesApp): PhoneFix {
        if (!allowed(app)) {
            val screen = app.resumed ?: error("请先回到助手页查一次附近地点并允许定位，或直接说出城市或地标。")
            check(screen.requestMapLocation()) { "未允许定位，可以直接说深圳天气，或深圳北站附近的咖啡店。" }
        }
        val manager = app.getSystemService(LocationManager::class.java)
        check(LocationManagerCompat.isLocationEnabled(manager)) { "请打开手机定位服务，或在问题中说出城市或地标。" }
        check(app.resumed != null || app.locationServiceActive) { "请在前台重新开启 Jarvis，让后台问答可以使用位置。" }
        val precise = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val providers = listOfNotNull(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER.takeIf { precise })
            .filter { manager.isProviderEnabled(it) }
        check(providers.isNotEmpty()) { "手机没有可用的定位来源，请开启精确定位或指定地标。" }
        fun valid(loc: Location): Boolean {
            val age = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1000000
            return age in 0..90000 && loc.hasAccuracy() && loc.accuracy in 0f..3000f
        }
        val last = providers.mapNotNull { manager.getLastKnownLocation(it) }.filter(::valid).minByOrNull { it.accuracy }
        val location = last ?: withTimeoutOrNull(12000L) {
            suspendCancellableCoroutine { pending ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (!valid(location) || !pending.isActive) return
                        manager.removeUpdates(this)
                        pending.resume(location)
                    }
                    @Deprecated("Legacy Android")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                pending.invokeOnCancellation { manager.removeUpdates(listener) }
                try {
                    providers.forEach { manager.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) }
                } catch (e: RuntimeException) {
                    manager.removeUpdates(listener)
                    throw e
                }
            }
        } ?: error("暂时无法定位，请到信号好的地方重试，或直接说出附近的地标。")
        return PhoneFix(location.longitude, location.latitude, !precise || location.accuracy > 200f)
    }
}
