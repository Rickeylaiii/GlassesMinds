package com.glassesminds.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class PhoneFix(val longitude: Double, val latitude: Double, val approximate: Boolean = false)
private class MapFailure(message: String) : IOException(message)

internal class AmapClient(
    private val endpoint: String = "https://mcp.amap.com/mcp",
    private val convertEndpoint: String = "https://restapi.amap.com/v3/assistant/coordinate/convert"
) {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).build()
    private var initialized: Session? = null

    fun reset() { initialized = null }
    private suspend fun connect(key: String): Session {
        initialized?.takeIf { it.key == key }?.let { return it }
        val session = Session(key)
        session.initialize()
        // AMap normally returns no Mcp-Session-Id. Share its negotiated protocol across turns.
        if (session.stateless) initialized = session
        return session
    }

    suspend fun answer(query: MapQuery, key: String, locate: suspend () -> PhoneFix): String {
        if (query is MapQuery.Clarify) return query.message
        if (key.isBlank()) return "请先在设置中填写高德 Key。"
        val fix = if ((query is MapQuery.Weather && query.city.isEmpty()) ||
            (query is MapQuery.Nearby && query.anchor.isEmpty())) locate() else null
        return try {
            val session = connect(key.trim())
            val center = fix?.let { session.convert(it) }
            when (query) {
                is MapQuery.Weather -> {
                    val city = if (center == null) query.city else {
                        val address = session.tool("maps_regeocode", JSONObject().put("location", center))
                        address.field("city").ifBlank { address.field("district") }.ifBlank { address.field("province") }
                    }
                    if (city.isEmpty()) return "无法确定当前城市，请直接说城市名。"
                    val data = session.tool("maps_weather", JSONObject().put("city", city))
                    forecast(data, query)
                }
                is MapQuery.Nearby -> {
                    val position = center ?: run {
                        val geo = session.tool("maps_geo", JSONObject().put("address", query.anchor))
                        val first = geo.optJSONArray("results")?.optJSONObject(0)
                        if (first == null || first.field("level") in listOf("国家", "省") ||
                            (first.field("level") == "市" && first.field("city").removeSuffix("市") != query.anchor.removeSuffix("市")))
                            return "未能定位这个地标，请加上城市和具体地点再试。"
                        first.field("location")
                    }
                    if (position.isBlank()) return "找不到这个地标，请加上城市名再试。"
                    val data = session.tool("maps_around_search", JSONObject()
                        .put("location", position).put("keywords", query.keywords).put("radius", query.radius.toString()))
                    places(data, query, fix?.approximate == true)
                }
                is MapQuery.Clarify -> query.message
            }
        } catch (e: CancellationException) { throw e }
        catch (e: MapFailure) { e.message ?: "高德查询失败。" }
        catch (_: IOException) { "高德网络请求失败，请检查网络后重试。" }
        catch (_: Exception) { "高德返回格式异常，请稍后重试。" }
    }

    private fun JSONObject.field(name: String) = (opt(name) as? String)?.trim().orEmpty()
    private fun forecast(data: JSONObject, query: MapQuery.Weather): String {
        val rows = data.optJSONArray("forecasts") ?: return "查不到该城市的天气，请确认城市名。"
        val days = query.days.mapNotNull { date ->
            val row = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .firstOrNull { it.field("date") == date.toString() } ?: return@mapNotNull null
            fun period(prefix: String, label: String): String {
                val weather = row.field(prefix + "weather")
                val temp = row.field(prefix + "temp").toIntOrNull()
                return if (weather.isBlank()) "" else label + weather + (temp?.let { "，${it}度" } ?: "")
            }
            val detail = listOf(period("day", "白天"), period("night", "夜间")).filter { it.isNotEmpty() }
            if (detail.isEmpty()) null else "${date.monthValue}月${date.dayOfMonth}日，" + detail.joinToString("。") + "。"
        }
        if (days.isEmpty()) return "高德暂时没有所选日期的天气预报。"
        return data.field("city").ifBlank { query.city } + "天气预报。\n" + days.joinToString("\n")
    }

    private fun places(data: JSONObject, query: MapQuery.Nearby, approximate: Boolean): String {
        val pois = data.optJSONArray("pois")
        val list = (0 until (pois?.length() ?: 0)).mapNotNull { index ->
            val item = pois?.optJSONObject(index) ?: return@mapNotNull null
            val name = item.field("name").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val address = item.field("address")
            name + if (address.isEmpty()) "" else "，$address"
        }.distinct().take(3)
        val region = query.anchor.ifBlank { if (approximate) "大致位置" else "你" }
        val area = "${region}附近${query.radius}米内"
        if (list.isEmpty()) return "${area}没有找到匹配的地点，请换个关键词或扩大范围。"
        return "$area，高德推荐以下地点。\n" + list.mapIndexed { i, place -> "${i + 1}、$place。" }.joinToString("\n")
    }

    private inner class Session(val key: String) {
        private val next = AtomicInteger(1)
        private var id: String? = null
        val stateless get() = id == null
        private var protocol = "2025-03-26"
        private fun base(url: String) = url.toHttpUrl().newBuilder().addQueryParameter("key", key)

        suspend fun initialize() {
            val init = rpc("initialize", JSONObject().put("protocolVersion", protocol).put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "GlassesMinds").put("version", "1.0")))
            protocol = init.getString("protocolVersion")
            rpc("notifications/initialized", JSONObject(), notification = true)
        }

        suspend fun convert(fix: PhoneFix): String {
            val pair = String.format(Locale.US, "%.6f,%.6f", fix.longitude, fix.latitude)
            val url = base(convertEndpoint).addQueryParameter("locations", pair).addQueryParameter("coordsys", "gps").build()
            val result = send(Request.Builder().url(url).build(), null)
            if (result.field("status") != "1") failure(result.field("info"))
            val parts = result.getString("locations").split(',')
            return String.format(Locale.US, "%.6f,%.6f", parts[0].toDouble(), parts[1].toDouble())
        }

        suspend fun tool(name: String, args: JSONObject): JSONObject {
            val result = rpc("tools/call", JSONObject().put("name", name).put("arguments", args))
            val text = result.optJSONArray("content")?.optJSONObject(0)?.field("text").orEmpty()
            if (result.optBoolean("isError")) failure(text)
            return result.optJSONObject("structuredContent") ?: JSONObject(text)
        }

        private suspend fun rpc(method: String, params: JSONObject, notification: Boolean = false): JSONObject {
            val requestId = if (notification) null else next.getAndIncrement()
            val payload = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
            if (requestId != null) payload.put("id", requestId)
            val req = Request.Builder().url(base(endpoint).build()).header("Accept", "application/json, text/event-stream")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
            id?.let { req.header("Mcp-Session-Id", it) }
            if (method != "initialize") req.header("MCP-Protocol-Version", protocol)
            val response = send(req.build(), requestId, notification)
            if (notification) return response
            if (response.has("error") || !response.has("result")) failure(response.toString())
            if (response.getInt("id") != requestId) throw MapFailure("高德响应编号不匹配，请重试。")
            return response.getJSONObject("result")
        }

        private fun failure(reason: String): Nothing = throw MapFailure(when {
            Regex("QUOTA|LIMIT|QPS|EXCEED|频率|配额", RegexOption.IGNORE_CASE).containsMatchIn(reason) -> "高德调用频率或额度已达上限，请稍后再试。"
            Regex("KEY|AUTH|SIGNATURE|密钥|权限", RegexOption.IGNORE_CASE).containsMatchIn(reason) -> "高德鉴权失败，请检查 Web 服务 Key 和权限。"
            "ENGINE_RESPONSE_DATA_ERROR" in reason -> "高德未查到结果，请补充城市、地点或关键词。"
            else -> "高德查询失败，请检查地点名称和服务设置。"
        })

        private suspend fun send(req: Request, requestId: Int?, notification: Boolean = false): JSONObject {
            // All supported tools are read-only. Never retry an API rejection or a cancelled call.
            val operation = when {
                requestId == null && !notification -> "convert"
                notification -> "initialized"
                requestId == 1 -> "initialize"
                else -> "tool"
            }
            suspend fun attempt(): JSONObject {
                val start = System.nanoTime()
                try {
                    return exchange(req, requestId, notification)
                } catch (e: Exception) {
                    android.util.Log.w("GlassesMap", "$operation ${e.javaClass.simpleName}")
                    throw e
                } finally {
                    android.util.Log.d("GlassesMap", "$operation ${(System.nanoTime() - start) / 1_000_000} ms")
                }
            }
            return try { attempt() }
            catch (e: MapFailure) { throw e }
            catch (_: IOException) {
                delay(300)
                attempt()
            }
        }

        private suspend fun exchange(req: Request, requestId: Int?, notification: Boolean): JSONObject =
            suspendCancellableCoroutine { continuation ->
                val call = http.newCall(req)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            try {
                                when (it.code) {
                                    401, 403 -> failure("AUTH")
                                    429 -> failure("LIMIT")
                                }
                                if (!it.isSuccessful) throw MapFailure("高德服务返回 HTTP ${it.code}，请稍后重试。")
                                it.header("Mcp-Session-Id")?.let { value -> id = value }
                                val data = when {
                                    notification -> JSONObject()
                                    it.header("Content-Type").orEmpty().startsWith("text/event-stream") -> {
                                        val source = checkNotNull(it.body).source()
                                        var obj: JSONObject
                                        do {
                                            val line = source.readUtf8LineStrict(1024L * 1024)
                                            obj = if (line.startsWith("data:")) JSONObject(line.drop(5).trim()) else JSONObject()
                                        } while (obj.optInt("id", -1) != requestId)
                                        obj
                                    }
                                    else -> {
                                        val source = checkNotNull(it.body).source()
                                        require(!source.request(1024L * 1024 + 1))
                                        JSONObject(source.readUtf8())
                                    }
                                }
                                if (continuation.isActive) continuation.resume(data)
                            } catch (e: Exception) {
                                if (continuation.isActive) continuation.resumeWithException(e)
                            }
                        }
                    }
                })
            }
    }
}
