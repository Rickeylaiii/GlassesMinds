package com.glassesminds.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class AmapTest {
    private val day = LocalDate.of(2026, 12, 11)
    private fun parse(text: String) = MapQuery.parse(text, day)

    @Test fun resolvesDatesAndLocalRequests() {
        assertEquals(MapQuery.Weather("深圳", listOf(day.plusDays(1))), parse("请问深圳明天天气怎么样？"))
        assertEquals(MapQuery.Weather("北京", listOf(day.plusDays(2))), parse("后天北京会不会下雨？"))
        assertEquals(MapQuery.Weather("", listOf(day)), parse("今天天气如何"))
        assertEquals(MapQuery.Weather("", listOf(day.plusDays(1))), parse("明天要不要带伞？"))
        assertEquals(MapQuery.Weather("上海", listOf(day, day.plusDays(1), day.plusDays(2))), parse("上海未来三天天气"))
        assertTrue(parse("北京下周天气") is MapQuery.Clarify)
        assertNull(parse("一加一等于几"))
        assertNull(parse("眼前有什么"))
    }

    @Test fun separatesLandmarkFromSearchTerms() {
        assertEquals(MapQuery.Nearby("深圳北站", "咖啡店", 1500), parse("帮我找一下深圳北站附近有哪些咖啡店？"))
        assertEquals(MapQuery.Nearby("", "药店", 500), parse("我附近500米内有没有药店"))
        assertEquals(MapQuery.Nearby("", "餐厅", 1500), parse("附近有什么好吃的？"))
        assertEquals(MapQuery.Nearby("", "便利店", 2000), parse("请问周围两公里的便利店"))
        assertEquals(MapQuery.Nearby("", "公共厕所", 1500), parse("离我最近的卫生间在哪儿"))
    }

    private fun MockWebServer.initSession() {
        enqueue(MockResponse().setHeader("Mcp-Session-Id", "session1")
            .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{"tools":{}}}}"""))
        enqueue(MockResponse().setResponseCode(202))
    }
    private fun MockWebServer.tool(id: Int, text: String, error: Boolean = false, event: Boolean = false) {
        val content = JSONObject().put("type", "text").put("text", text)
        val result = JSONObject().put("content", JSONArray().put(content)).put("isError", error)
        val data = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        enqueue(if (event) MockResponse().setHeader("Content-Type","text/event-stream")
            .setBody("event: message\ndata: $data\n\n") else MockResponse().setBody(data.toString()))
    }
    private fun MockWebServer.client() = AmapClient(url("/mcp").toString(), url("/convert").toString())

    @Test fun mcpHandshakeForecastByDateAndNoLocation() = runBlocking {
        MockWebServer().use { server ->
            server.initSession()
            server.tool(2, """{"city":"深圳市","forecasts":[{"date":"2026-12-11","dayweather":"晴"},{"date":"2026-12-12","dayweather":"小雨","daytemp":"16","nightweather":"阴","nighttemp":"11"}]}""", event = true)
            val result = server.client().answer(parse("明天深圳天气")!!,"test-key") { error("must not request location") }
            assertTrue(result.contains("12月12日") && result.contains("小雨") && result.contains("11度") && !result.contains("晴"))
            val init = server.takeRequest()
            assertEquals("/mcp?key=test-key", init.path)
            assertNull(init.getHeader("Authorization"))
            assertEquals("initialize", JSONObject(init.body.readUtf8()).getString("method"))
            val ack = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("notifications/initialized", ack.getString("method"))
            assertFalse(ack.has("id"))
            val call = server.takeRequest()
            assertEquals("session1", call.getHeader("Mcp-Session-Id"))
            val params = JSONObject(call.body.readUtf8()).getJSONObject("params")
            assertEquals("maps_weather", params.getString("name"))
            assertEquals("深圳", params.getJSONObject("arguments").getString("city"))
        }
    }

    @Test fun currentPositionConvertedOnceAndReducesDuplicatePlaces() = runBlocking {
        MockWebServer().use { server ->
            server.initSession()
            server.enqueue(MockResponse().setBody("""{"status":"1","locations":"114.02504937066,22.607200520834"}"""))
            server.tool(2, """{"pois":[{"name":"小店","address":"北街"},{"name":"小店","address":"北街"},{"name":"商店","address":[]}]}""")
            var fixes = 0
            val result = server.client().answer(parse("附近500米的便利店")!!, "test") {
                fixes++
                PhoneFix(114.02, 22.61, true)
            }
            assertEquals(1, fixes)
            assertTrue(result.contains("大致位置") && result.contains("北街") && result.contains("2、商店") && !result.contains("[]"))
            repeat(2) { server.takeRequest() }
            val convert = server.takeRequest().requestUrl!!
            assertEquals("114.020000,22.610000", convert.queryParameter("locations"))
            assertEquals("gps", convert.queryParameter("coordsys"))
            val params = JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("params")
            assertEquals("maps_around_search", params.getString("name"))
            val args = params.getJSONObject("arguments")
            assertEquals("114.025049,22.607201", args.getString("location"))
            assertEquals("便利店", args.getString("keywords"))
            assertEquals("500", args.getString("radius"))
        }
    }

    @Test fun landmarkSkipsGpsAndEmptyPoisDoNotFabricateResults() = runBlocking {
        MockWebServer().use { server ->
            server.initSession()
            server.tool(2, """{"results":[{"location":"114.2,22.6","level":"公交地铁站点"}]}""")
            server.tool(3, """{"pois":[]}""")
            val result = server.client().answer(parse("深圳北站附近的花店")!!, "test") { error("GPS not needed") }
            assertTrue("没有找到" in result)
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun authErrorNeverEchoesCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.initSession()
            server.tool(2, "INVALID_USER_KEY secret-value", true)
            val result = server.client().answer(parse("北京天气")!!,"secret-value") { error("unexpected location") }
            assertTrue("鉴权失败" in result && "secret-value" !in result)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun statelessConnectionReusesHandshakeAndHandlesCityLookup() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"id":1,"result":{"protocolVersion":"2025-03-26"}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(MockResponse().setBody("""{"status":"1","locations":"114.02,22.61"}"""))
            server.tool(2, """{"city":"深圳市","district":"龙华区"}""")
            val forecast = """{"city":"深圳市","forecasts":[{"date":"2026-12-11","dayweather":"晴","daytemp":"20"}]}"""
            server.tool(3, forecast)
            server.tool(4, forecast)
            val client = server.client()
            assertTrue("深圳市" in client.answer(parse("今天天气")!!, "test") { PhoneFix(114.02, 22.61) })
            assertTrue("20度" in client.answer(parse("深圳天气")!!, "test") { error("GPS not needed") })
            assertEquals(6, server.requestCount)
            repeat(4) { server.takeRequest() }
            val city = JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("params")
                .getJSONObject("arguments").getString("city")
            assertEquals("深圳市", city)
        }
    }

    @Test fun missingKeyAndUnrelatedQuestionsDoNotRequireLocation() = runBlocking {
        assertTrue("Key" in AmapClient().answer(parse("我附近的药店")!!, "") { error("GPS not needed") })
        assertNull(parse("最近的新闻"))
        assertNull(parse("今天天气怎么样用日语怎么说"))
        assertNull(parse("三角形内角和多少度"))
    }
}
