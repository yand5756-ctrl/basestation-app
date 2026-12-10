package com.example.basestation.data

import com.example.basestation.model.AddressResult
import android.util.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@Serializable
data class NominatimItem(
    @SerialName("display_name") val displayName: String = "",
    val lat: String = "0",
    val lon: String = "0"
)

@Serializable
data class TencentGeocodeResponse(
    val status: Int = -1,
    val message: String = "",
    val result: TencentGeocodeResult? = null
)

@Serializable
data class TencentGeocodeResult(
    val address: String = "",
    val title: String = "",
    val location: TencentLocation? = null
)

@Serializable
data class TencentLocation(
    val lat: Double = 0.0,
    val lng: Double = 0.0
)

@Serializable
data class AmapGeocodeResponse(
    val status: String = "0",
    val info: String = "",
    val infocode: String = "",
    val geocodes: List<AmapGeocode> = emptyList()
)

@Serializable
data class AmapGeocode(
    @SerialName("formatted_address") val formattedAddress: String = "",
    val location: String = ""
)

object GeocodingApi {
    private val json = Json { ignoreUnknownKeys = true }

    // 国内访问外国站经常超时, 20 秒 + 重试 1 次
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    const val GEOCODING_FAILED_MSG =
        "地址解析失败，Nominatim 在国内经常连不上，试试填腾讯/高德 Key，或直接输入经纬度，或开 VPN再试"

    const val NOMINATIM_403_MSG =
        "Nominatim 返回 403 被拒绝：即使开 VPN 也可能被封（User-Agent 不合规、被限流、或 VPN IP 被封），Nominatim 在国内不可靠，请优先填腾讯/高德 Key，或直接输入经纬度"

    /** 直接输入经纬度, 如 "39.08,117.20" 或 "39.08 117.20", 跳过地址解析 */
    fun parseLatLon(query: String): AddressResult? {
        val parts = query.trim().split(Regex("[,，\\s]+")).filter { it.isNotBlank() }
        if (parts.size != 2) return null
        val lat = parts[0].toDoubleOrNull() ?: return null
        val lon = parts[1].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        // 排除纯整数之类误判: 至少一个带小数点才算经纬度
        if (!parts[0].contains('.') && !parts[1].contains('.')) return null
        return AddressResult("经纬度 $lat, $lon", lat, lon)
    }

    /** 日志里绝不打 Key: 把 url 中 key=... 的值遮掉 */
    private fun maskKey(url: String): String =
        url.replace(Regex("([?&]key=)[^&]*"), "$1***")

    /**
     * 只重试超时/断连/5xx 这类临时失败。
     * 4xx (尤其 403) 是服务器明确拒绝, 重试也没用, 立即失败并给出中文原因,
     * 不然用户会白等两个 20 秒超时还只看到一句 "HTTP 403"。
     * 每次请求都在 Logcat 打状态码 + 响应前 200 字 (不含 Key), 方便用户反馈时定位是哪个服务报的什么错。
     */
    private fun executeWithRetry(request: Request, tag: String = ""): String {
        var last: IOException? = null
        repeat(2) {
            try {
                client.newCall(request).execute().use { resp ->
                    val code = resp.code
                    val body = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        Log.w("Geocoding", "$tag HTTP $code url=${maskKey(request.url.toString())} body=${body.take(200)}")
                        if (code in 400..499) {
                            throw IOException(
                                if (code == 403) "HTTP 403 (服务器拒绝了请求，可能是 User-Agent 不合规、被限流、或 VPN IP 被封)"
                                else "HTTP $code (请求被服务器拒绝)"
                            )
                        }
                        throw IOException("HTTP $code")
                    }
                    Log.d("Geocoding", "$tag HTTP 200 body=${body.take(200)}")
                    return body
                }
            } catch (e: IOException) {
                last = e
                // 4xx 不重试
                if (e.message?.contains("HTTP 4") == true) throw e
            }
        }
        throw last ?: IOException("网络请求失败")
    }

    /** 腾讯地图: 国内首选, 需 Key, 返回 GCJ-02 坐标 (与 OpenCellID 的 WGS-84 有约几百米偏差, 可接受) */
    private fun searchTencent(query: String, key: String): List<AddressResult> {
        val url = "https://apis.map.qq.com/ws/geocoder/v1/?address=" +
            URLEncoder.encode(query, "UTF-8") + "&key=" + URLEncoder.encode(key, "UTF-8")
        val body = executeWithRetry(Request.Builder().url(url).build(), "腾讯")
        val data = json.decodeFromString<TencentGeocodeResponse>(body)
        if (data.status != 0) throw IOException("腾讯地图: ${data.message} (status=${data.status})")
        val loc = data.result?.location ?: throw IOException("腾讯地图: 未返回地址结果, 请把地址写完整, 比如加上市区街道")
        val name = listOf(data.result.address, data.result.title)
            .filter { it.isNotBlank() }.joinToString(" ").ifBlank { query }
        return listOf(AddressResult(name, loc.lat, loc.lng))
    }

    /** 高德: 国内第二顺位, 需 Key, location 是 "经度,纬度" (注意顺序) */
    private fun searchAmap(query: String, key: String): List<AddressResult> {
        val url = "https://restapi.amap.com/v3/geocode/geo?key=" +
            URLEncoder.encode(key, "UTF-8") + "&address=" +
            URLEncoder.encode(query, "UTF-8") + "&output=json"
        val body = executeWithRetry(Request.Builder().url(url).build(), "高德")
        val data = json.decodeFromString<AmapGeocodeResponse>(body)
        if (data.status != "1") throw IOException("高德: ${data.info} (infocode=${data.infocode})")
        if (data.geocodes.isEmpty()) throw IOException("高德: 未返回地址结果, 请把地址写完整, 比如加上市区街道")
        return data.geocodes.mapNotNull { g ->
            val parts = g.location.split(",")
            if (parts.size != 2) return@mapNotNull null
            val lon = parts[0].toDoubleOrNull() ?: return@mapNotNull null
            val lat = parts[1].toDoubleOrNull() ?: return@mapNotNull null
            AddressResult(g.formattedAddress.ifBlank { query }, lat, lon)
        }
    }

    /** Nominatim: 最后兜底, 不用 Key, 但在国内经常连不上 */
    private fun searchNominatim(query: String, limit: Int = 5): List<AddressResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?format=json&q=$encoded&limit=$limit&addressdetails=1"
        val request = Request.Builder()
            .url(url)
            // Nominatim 强制要求有辨识度的 User-Agent, 缺了/用默认的就会 403;
            // 即使带了正确的 UA, VPN 出口 IP 被封也照样 403, 所以它只能做最后兜底
            .header("User-Agent", "BasestationApp/1.0 (contact: user@example.com)")
            .header("Accept-Language", "zh-CN")
            .header("Accept", "application/json")
            .build()
        val body = executeWithRetry(request, "Nominatim")
        val items = json.decodeFromString<List<NominatimItem>>(body)
        return items.mapNotNull {
            val lat = it.lat.toDoubleOrNull() ?: return@mapNotNull null
            val lon = it.lon.toDoubleOrNull() ?: return@mapNotNull null
            AddressResult(it.displayName, lat, lon)
        }
    }

    /**
     * 顺序: 腾讯 (有 Key) -> 高德 (有 Key) -> Nominatim (最后兜底)
     * 全部失败时抛出中文提示, 不把原始英文超时堆栈直接甩给用户
     */
    suspend fun searchAddress(
        query: String,
        tencentKey: String = "",
        amapKey: String = "",
        limit: Int = 5
    ): List<AddressResult> {
        if (query.isBlank()) return emptyList()
        val errors = mutableListOf<String>()
        if (tencentKey.isNotBlank()) {
            try {
                val r = searchTencent(query, tencentKey.trim())
                if (r.isNotEmpty()) return r
                errors += "腾讯: 未返回地址结果"
            } catch (e: Exception) { errors += "腾讯: ${e.message}" }
        }
        if (amapKey.isNotBlank()) {
            try {
                val r = searchAmap(query, amapKey.trim())
                if (r.isNotEmpty()) return r
                errors += "高德: 未返回地址结果"
            } catch (e: Exception) { errors += "高德: ${e.message}" }
        }
        try {
            val r = searchNominatim(query, limit)
            if (r.isNotEmpty()) return r
            errors += "Nominatim: 未返回地址结果"
        } catch (e: Exception) { errors += "Nominatim: ${e.message}" }
        // 全部失败时把每个服务的原样报错都亮出来, 不再只留一句通用提示:
        // 常见坑: 高德 Key 必须是 Web 服务类型, JS / Android SDK 的 Key 在这里会报 INVALID_USER_KEY。
        val detail = errors.joinToString("；")
        val extra = when {
            detail.contains("INVALID_USER_KEY") ->
                "高德 Key 必须是 Web 服务类型: 在高德开放平台控制台新建 Key 时选「Web 服务」, JS / Android SDK 的 Key 在这里会报 INVALID_USER_KEY, 换一个 Web 服务 Key 再试。"
            detail.contains("403") ->
                "Nominatim 在国内不可靠, 即使开 VPN 也可能被封（User-Agent 不合规、被限流、或 VPN IP 被封）。"
            else -> ""
        }
        throw Exception("地址解析失败，各服务返回：$detail。$extra 请优先填腾讯/高德 Key，或直接输入经纬度。")
    }
}
