package com.glassesminds.app

import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer

internal object AppCommands {
    private val command = Regex("""^(?:heyjarvis|jarvis|贾维斯)?[,，]?(?:麻烦|请|請)?(?:帮我|幫我|给我|替我)?(?:打开|打開|启动|啟動|开启|open|launch)(?:一下)?(?:手机上的?|手机的)?(.+?)$""")
    private val aliases = mapOf(
        "淘宝" to "com.taobao.taobao", "淘寶" to "com.taobao.taobao", "手机淘宝" to "com.taobao.taobao", "taobao" to "com.taobao.taobao",
        "网易云音乐" to "com.netease.cloudmusic", "网易云" to "com.netease.cloudmusic",
        "網易雲音樂" to "com.netease.cloudmusic",
        "b站" to "tv.danmaku.bili", "哔哩哔哩" to "tv.danmaku.bili", "哔哩哔哩动画" to "tv.danmaku.bili",
        "bilibili" to "tv.danmaku.bili", "嗶哩嗶哩" to "tv.danmaku.bili", "比利比利" to "tv.danmaku.bili"
    )
    fun normalize(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase().filterNot(Char::isWhitespace)
    fun target(input: String): String? {
        val text = normalize(input).trimEnd('。', '.', '!', '，', ',')
        if (text.endsWith('?') || text.endsWith("吗") || text.contains("怎么")) return null
        if ((text.startsWith("open") || text.startsWith("launch")) &&
            !Regex("""(?i)^\s*(open|launch)\s+""").containsMatchIn(input)) return null
        val raw = command.matchEntire(text)?.groupValues?.get(1) ?: return null
        return raw.removeSuffix("吧").removeSuffix("应用").removeSuffix("app").trim('“','”','「','」','"')
            .takeIf { it.isNotEmpty() && it.length <= 48 }
    }
    fun knownPackage(target: String) = aliases[target]

    suspend fun resolve(pm: PackageManager, target: String): Intent = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val known = knownPackage(target)
        if (known != null) intent.setPackage(known)
        val matches = pm.queryIntentActivities(intent, 0).filter {
            it.activityInfo.exported && (if (known != null) it.activityInfo.packageName == known
                else normalize(it.loadLabel(pm).toString()) == target)
        }.distinctBy { it.activityInfo.packageName }
        check(matches.isNotEmpty()) { "没有找到这个应用，请确认已安装并使用桌面上的完整名称。" }
        check(matches.size == 1) { "有多个同名应用，请从手机桌面选择。" }
        val activity = matches.single().activityInfo
        Intent.makeMainActivity(android.content.ComponentName(activity.packageName, activity.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }
}

internal data class LaunchResult(val message: String, val read: Boolean = true)

internal suspend fun GlassesApp.openIfRequested(text: String): LaunchResult? {
    val target = AppCommands.target(text) ?: return null
    val intent = try { AppCommands.resolve(packageManager, target) }
        catch (e: IllegalStateException) { return LaunchResult(e.message ?: "找不到应用。") }
    val foreground = resumed
    return try {
        if (foreground != null) {
            foreground.startActivity(intent)
            LaunchResult("正在打开$target。", read = false)
        } else if (JarvisService.offerLaunch(this, intent, target)) {
            LaunchResult("请点通知打开$target。")
        } else LaunchResult("请回到眼镜助手再打开应用，或允许通知。")
    } catch (_: android.content.ActivityNotFoundException) { LaunchResult("应用已不可用，请检查是否已安装。") }
      catch (_: SecurityException) { LaunchResult("系统阻止了打开应用，请检查权限。") }
}
