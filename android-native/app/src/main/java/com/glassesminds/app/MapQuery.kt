package com.glassesminds.app

import java.text.Normalizer
import java.time.LocalDate
import java.time.ZoneId

internal sealed class MapQuery {
    data class Weather(val city: String, val days: List<LocalDate>) : MapQuery()
    data class Nearby(val anchor: String, val keywords: String, val radius: Int) : MapQuery()
    data class Clarify(val message: String) : MapQuery()

    companion object {
        private val weather = Regex("天气|气温|下雨|下雪|降雨|带伞|冷不冷|热不热|多少度|\\b(weather|rain|sunny|cloudy|temperature)\\b", RegexOption.IGNORE_CASE)
        private val nearby = Regex("附近|周边|周围|离我最近|离这里最近|最近的")
        private val radius = Regex("""(\d+(?:\.\d+)?|[一二两三四五六七八九十半])(公里|千米|米|km|m)(?:范围)?内?""", RegexOption.IGNORE_CASE)
        private val weekdays = Regex("(?:星期|周|礼拜)([一二三四五六日天])")
        private val lead = Regex("^(?:(?:hey)?jarvis|贾维斯|请问|麻烦|请|帮我|给我|能不能|可以|查一查|查一下|查查|查询一下|查询|查|找一找|找一下|找找|找|搜索一下|搜索|搜一下|搜|看一下|看看|告诉我|推荐一下|推荐|我想知道|我想去|我想找|在)+", RegexOption.IGNORE_CASE)
        private val local = setOf("", "我", "我的", "我这", "我这里", "我这边", "我这儿", "这里", "这边", "本地", "当地", "当前", "当前位置", "我现在", "我所在位置", "我所在城市", "我所在的城市", "我所在的地方", "这儿", "身边", "家门口", "我现在的位置")
        private fun String.place() = trim('的', '在', '，', ',').let { if (it in local) "" else it }

        fun parse(question: String, today: LocalDate = LocalDate.now(ZoneId.of("Asia/Shanghai"))): MapQuery? {
            if (question.length > 180 || Regex("翻译|怎么说|是什么意思|天气预报原理|最近的新闻|最近的消息|内角|角度|电池温度|多少度电").containsMatchIn(question)) return null
            val raw = Normalizer.normalize(question, Normalizer.Form.NFKC)
                .replace("天氣", "天气").replace("氣溫", "气温").replace("週邊", "周边")
                .trim().trimEnd('。', '.', '!', '?', '吧', '呢', '呀', '啊', '吗')
            val text = raw.filterNot { it.isWhitespace() || it in ",，" }.replaceFirst(lead, "")
            if (weather.containsMatchIn(raw)) {
                val week = weekdays.find(text)
                val day = when {
                    "大后天" in text -> 3
                    "后天" in text -> 2
                    "明天" in text || "明早" in text || "明晚" in text || raw.contains("tomorrow", true) -> 1
                    week != null -> ("一二三四五六日".indexOf(week.groupValues[1].replace("天", "日")) + 8 - today.dayOfWeek.value) % 7
                    else -> 0
                }
                val count = when {
                    Regex("未来[三3]天|这[三3]天").containsMatchIn(text) -> 3
                    Regex("未来[四4]天|这[四4]天|未来几天|最近几天").containsMatchIn(text) -> 4
                    else -> 1
                }
                if (day > 3 || Regex("昨天|上周|下周|一周|七天|周末|\\d+月\\d+").containsMatchIn(text))
                    return Clarify("高德提供今天到大后天的预报，请指定这四天中的一天。")
                if (Regex("""(?i)\b(weather|rain|temperature|cloudy|sunny)\b""").containsMatchIn(raw)) {
                    val city = Regex("""(?i)\bin\s+(.+?)(?:\s+today|\s+tomorrow)?$""").find(raw)?.groupValues?.get(1)
                        ?: raw.substringBefore(" weather", "").takeUnless { it.contains(" ") }.orEmpty()
                    return Weather(city, listOf(today.plusDays(day.toLong())))
                }
                val base = text.replace(Regex("未来[三四34几]天|这[三四34]天|最近几天|大后天|后天|明天|明晚|明早|今天|今晚|今早|今日|现在|目前|早上|上午|下午|晚上|白天|夜间|出门|实时|预报|情况|我想问一下"), "")
                    .replace(weekdays, "").replaceFirst(lead, "").replace(nearby, "")
                val match = weather.find(base)
                val city = if (match != null) {
                    val before = base.substring(0, match.range.first)
                        .replace(Regex("(会不会|会|要不要|需不需要|需要|要|用不用|有没有|有|是|大概|有多少|是多少|几|的|是否)+$"), "").place()
                    if (before.isNotEmpty()) before
                    else base.substring(match.range.last + 1).replace(Regex("怎么样|怎样|如何|好不好|多少度|好么|是否|有没有|会不会|下雨|气温|天气|晴天|需要|带伞|会|要不要|下雪|什么样|是多少|多少|是", RegexOption.IGNORE_CASE), "").place()
                } else ""
                return Weather(city, List(count) { today.plusDays((day + it).toLong()) })
            }
            val marker = nearby.find(text) ?: return null
            if (marker.value == "最近的" && marker.range.first != 0 && !text.startsWith("我")) return null
            val range = radius.find(text)
            val metres = range?.let {
                val n = it.groupValues[1]
                val amount = n.toDoubleOrNull() ?: when (n) {
                    "半" -> 0.5
                    "两" -> 2.0
                    else -> ("一二三四五六七八九十".indexOf(n) + 1).toDouble()
                }
                (amount * if (it.groupValues[2].lowercase() in listOf("米", "m")) 1 else 1000).toInt()
            } ?: 1500
            if (metres !in 1..50000) return Clarify("请输入一米到五十公里之间的搜索范围。")
            val anchor = text.substring(0, marker.range.first).replace(radius, "").place()
            val terms = text.substring(marker.range.last + 1).replace(radius, "")
                .replaceFirst(lead, "")
                .replace(Regex("^(?:的|有哪几家|有哪几个|有哪些|有没有|有什么|有啥|哪里有|哪有|有|最近的|一家|一个|几家|几个|可以|去|想去|想吃|找|推荐|比较好吃的)+"), "")
                .replace(Regex("(在哪里|在哪儿|在哪|怎么走|有哪些|有什么|推荐|有没有|有吗|哪家好|的地方|的店铺)+$"), "")
            val keywords = when (terms) {
                "", "地点", "地点查询", "有什么", "商家", "好玩的" -> "美食|购物|风景名胜"
                "好吃的", "吃的", "吃饭", "吃饭的", "餐饮" -> "餐厅"
                "厕所", "卫生间", "洗手间" -> "公共厕所"
                else -> terms
            }
            return Nearby(anchor, keywords, metres)
        }
    }
}
