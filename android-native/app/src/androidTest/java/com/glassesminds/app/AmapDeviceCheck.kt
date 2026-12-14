package com.glassesminds.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import java.io.File

/** Default smoke test uses public landmarks. Live location requires explicit mode and Android consent. */
class AmapDeviceCheck : Instrumentation() {
    private var live = false
    override fun onCreate(arguments: Bundle?) {
        live = arguments?.getString("mode") == "live"
        start()
    }

    override fun onStart() {
        val out = Bundle()
        val input = File(targetContext.cacheDir, "amap-import")
        try {
            val store = SettingsStore(targetContext)
            val old = store.load()
            val key = if (input.exists()) input.readText().trim() else old.amapKey
            input.delete()
            check(key.isNotEmpty())
            if (key != old.amapKey) store.save(old.copy(amapKey = key))
            val saved = store.load()
            check(saved.copy(amapKey = old.amapKey) == old && saved.amapKey == key)
            check(targetContext.getSharedPreferences("settings", 0).all.values.none { it.toString().contains(key) })
            out.putString("settings", "encrypted, other options unchanged")
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            lateinit var vm: GlassesViewModel
            runOnMainSync { vm = activity.model }
            if (live) {
                runOnMainSync { vm.question("附近的咖啡店"); vm.ask() }
                val until = SystemClock.elapsedRealtime() + 150000
                while (vm.state.value.working != null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(120)
                val answer = vm.state.value.answer
                runOnMainSync { vm.reader.stop() }
                out.putBoolean("locationGranted", PhoneLocation.allowed(activity))
                val count = answer.lines().count { it.matches(Regex("^[1-3]、.*")) }
                out.putInt("resultCount", count)
                if (count == 0) out.putString("status", answer.substringBefore('。').take(55))
                check(count > 0 || "没有找到匹配" in answer)
                finish(Activity.RESULT_OK, out)
                return
            }
            for ((label, question) in listOf("forecast" to "深圳明天天气怎么样", "places" to "深圳北站附近有哪些咖啡店")) {
                runOnMainSync { vm.question(question); vm.ask() }
                val until = SystemClock.elapsedRealtime() + 100000
                while (vm.state.value.working != null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(80)
                runOnMainSync { vm.reader.stop() }
                val answer = vm.state.value.answer
                out.putString(label, answer.take(140))
                check(vm.state.value.error == null && if (label == "forecast") "白天" in answer else "1、" in answer)
            }
            val client = AmapClient()
            runBlocking {
                for (text in listOf("今天天气怎么样", "附近的咖啡店")) {
                    val answer = client.answer(checkNotNull(MapQuery.parse(text)), key) { PhoneFix(114.0207, 22.6112) }
                    out.putString(text, answer.take(80))
                    check(if ("天气" in text) "白天" in answer else "1、" in answer)
                }
            }
            finish(Activity.RESULT_OK, out)
        } catch (e: Exception) {
            out.putString("failure", e.javaClass.simpleName + " line " + e.stackTrace.firstOrNull()?.lineNumber)
            finish(Activity.RESULT_CANCELED, out)
        } finally { input.delete() }
    }
}
