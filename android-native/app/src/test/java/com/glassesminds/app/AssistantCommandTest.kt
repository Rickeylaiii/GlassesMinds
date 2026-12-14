package com.glassesminds.app

import org.junit.Assert.*
import org.junit.Test

class AssistantCommandTest {
    @Test fun commonWakeTranscripts() {
        val examples = mapOf(
            "打开淘宝。" to "com.taobao.taobao",
            "Jarvis，请帮我打开一下网易云音乐！" to "com.netease.cloudmusic",
            "启动网易云" to "com.netease.cloudmusic",
            "打开 B 站" to "tv.danmaku.bili",
            "打开哔哩哔哩" to "tv.danmaku.bili",
            "Open bilibili." to "tv.danmaku.bili"
        )
        examples.forEach { (text, pkg) -> assertEquals(text, pkg, AppCommands.target(text)?.let(AppCommands::knownPackage)) }
        assertEquals("计算器", AppCommands.target("请打开手机上的计算器"))
    }

    @Test fun noIncidentalLaunch() {
        listOf("我不想打开淘宝", "怎么打开淘宝", "打开淘宝后怎么退款？", "打开淘宝吗？",
            "OpenAI 是什么", "帮我翻译打开淘宝", "不要启动B站", "打开").forEach {
            assertNull(it, AppCommands.target(it))
        }
        assertNull(AppCommands.target("打开淘宝并下单")?.let(AppCommands::knownPackage))
    }

    @Test fun shortAndLongSpeech() {
        assertEquals(listOf("1加1等于2。"), speechChunks("1 + 1 = 2。"))
        assertEquals(listOf("你好！", "今天是晴天。"), speechChunks("**你好！**\n今天是晴天。"))
        val long = "这是一个长回答".repeat(80)
        val chunks = speechChunks(long)
        assertEquals(long, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 80 })
        assertTrue(speechChunks("...").isEmpty())
    }
}
