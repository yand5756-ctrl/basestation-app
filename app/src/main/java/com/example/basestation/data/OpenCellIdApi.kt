package com.example.basestation.data

import android.util.Log
import com.example.basestation.model.CellTower
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.*

@Serializable
data class OpenCellIdResponse(
    val cells: List<OpenCellIdCell> = emptyList(),
    // 失败时 OpenCellID 返回 {"error":{"code":3,"message":"..."}} 或 {"error":"..."}
    val error: OpenCellIdError? = null
)

@Serializable
data class OpenCellIdError(
    val code: Int = 0,
    val message: String = ""
)

@Serializable
data class OpenCellIdCell(
    val radio: String = "",
    val mcc: Int = 0,
    val mnc: Int = 0,
    @SerialName("lac") val lac: Long = 0,
    // 关键: getInArea 返回的字段头是 lat,lon,mcc,mnc,lac,cellid,...,radio,rnc,cid,tac,...
    // 真正的基站 ID 在 "cellid" 里, "cid" 只是子字段, 对 GSM/UMTS 常常是 0。
    // 之前只读 "cid" 不读 "cellid", 所以界面上 CID 全是 0。
    @SerialName("cellid") val cellid: Long = 0,
    @SerialName("cid") val cid: Long = 0,
    @SerialName("tac") val tac: Long = 0,
    @SerialName("rnc") val rnc: Long = 0,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val range: Int = 0,
    val samples: Int = 0
)

object OpenCellIdApi {
    private const val TAG = "OpenCellIdApi"
    private val json = Json { ignoreUnknownKeys = true }

    /** OpenCellID 单次查询面积上限 4,000,000 平方米 (4 平方公里), 超了就报 400 */
    const val MAX_BBOX_AREA_SQ_M = 4_000_000.0
    /** 半边长上限: 2km x 2km = 4,000,000 平方米, 留一点余量用 950m */
    const val MAX_BBOX_HALF_SIDE_M = 950

    /**
     * 上次查询时如果因为 OpenCellID 面积上限把查询框缩小了, 这里会有一条中文提示,
     * ViewModel 成功后把它显示出来; 没被限就为 null。
     */
    var lastBboxNote: String? = null
        private set

    // OpenCellID 也是外国站, 国内可能较慢: 20 秒超时 + 重试 1 次 (只重试超时/断连/5xx)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun getCellsInArea(
        apiKey: String,
        lat: Double,
        lon: Double,
        radiusMeters: Int = 1000,
        limit: Int = 50
    ): List<CellTower> {
        if (apiKey.isBlank() || apiKey == "YOUR_API_KEY") {
            throw Exception("还没填 OpenCellID Key, 去 opencellid.org 免费注册, 填到 OpenCellID Key 那一栏")
        }
        // getInArea 只认 BBOX, 不认 lat/lon/radius 参数!
        // 之前传 lat/lon/radius 会被当成非法参数, 直接返回 HTTP 400 Invalid input data。
        // BBOX 格式: latmin,lonmin,latmax,lonmax (先纬度后经度)
        val halfSideM = min(radiusMeters, MAX_BBOX_HALF_SIDE_M)
        lastBboxNote = if (halfSideM < radiusMeters) {
            "提示：OpenCellID 单次查询最多 4 平方公里，已把 ${radiusMeters}m 半径的查询框限到约 1.9km×1.9km，只显示这个范围内的基站；想看更广的范围，请把半径改小或挪一下中心点"
        } else {
            null
        }
        val latDelta = halfSideM / 111320.0
        val lonDelta = halfSideM / (111320.0 * cos(Math.toRadians(lat)))
        val latMin = (lat - latDelta).coerceIn(-90.0, 90.0)
        val latMax = (lat + latDelta).coerceIn(-90.0, 90.0)
        val lonMin = (lon - lonDelta).coerceIn(-180.0, 180.0)
        val lonMax = (lon + lonDelta).coerceIn(-180.0, 180.0)
        val bbox = String.format(
            Locale.US, "%.6f,%.6f,%.6f,%.6f", latMin, lonMin, latMax, lonMax
        )
        val safeLimit = limit.coerceIn(1, 50) // OpenCellID limit 最大 50
        val url = "https://opencellid.org/cell/getInArea" +
            "?key=$apiKey&BBOX=$bbox&format=json&limit=$safeLimit"
        val request = Request.Builder().url(url).build()

        var last: Exception? = null
        repeat(2) { attempt ->
            try {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        // 4xx 是参数/Key 问题, 重试也没用, 直接报真实原因; 只重试超时/5xx
                        val detail = parseErrorDetail(resp.code, body)
                        // 日志里只记 BBOX、状态码和返回正文, 绝不记带 Key 的 URL
                        Log.w(TAG, "getInArea failed HTTP ${resp.code} BBOX=$bbox body=${body.take(500)}")
                        if (resp.code in 400..499) throw IOException(detail)
                        throw IOException("OpenCellID 服务器错误 HTTP ${resp.code}：$detail")
                    }
                    val data = json.decodeFromString<OpenCellIdResponse>(body)
                    if (data.error != null) {
                        throw IOException("OpenCellID 返回错误 code=${data.error.code}：${data.error.message}")
                    }
                    val towers = data.cells.map {
                        val dist = haversineMeters(lat, lon, it.lat, it.lon).toInt()
                        // CID 优先取 cellid (真正的基站 ID), 其次 cid, NR 再 fallback 到 tac;
                        // LAC 优先取 lac, LTE/NR 的 lac 常为 0 时取 tac
                        val effectiveCid = when {
                            it.cellid > 0 -> it.cellid
                            it.cid > 0 -> it.cid
                            it.tac > 0 -> it.tac
                            else -> 0L
                        }
                        val effectiveLac = when {
                            it.lac > 0 -> it.lac
                            it.tac > 0 -> it.tac
                            else -> 0L
                        }
                        CellTower(
                            radio = it.radio, mcc = it.mcc, mnc = it.mnc,
                            lac = effectiveLac, cid = effectiveCid,
                            lat = it.lat, lon = it.lon,
                            range = it.range, samples = it.samples,
                            distanceMeters = dist
                        )
                    }
                    // 打一条原始字段日志 (不含 Key), 确认 cellid/cid/tac 映射是否对上
                    if (data.cells.isNotEmpty()) {
                        val first = data.cells.first()
                        Log.i(
                            TAG, "first cell raw: radio=${first.radio} mcc=${first.mcc} " +
                                "mnc=${first.mnc} lac=${first.lac} cellid=${first.cellid} " +
                                "cid=${first.cid} tac=${first.tac} rnc=${first.rnc} " +
                                "samples=${first.samples} range=${first.range} " +
                                "-> mapped lac=${towers.first().lac} cid=${towers.first().cid}"
                        )
                    }
                    return towers.sortedBy { it.distanceMeters }
                }
            } catch (e: IOException) {
                last = e
                // 4xx / 已翻译好的 OpenCellID 报错不重试
                if (e.message?.contains("HTTP 4") == true ||
                    e.message?.startsWith("OpenCellID 返回") == true
                ) throw e
                if (attempt == 0) {
                    // 超时/断连/5xx 才重试 1 次 (OkHttp 的 Call 只能执行一次, 每次循环新建 Call)
                    Log.w(TAG, "getInArea attempt ${attempt + 1} failed, retrying: ${e.message}")
                }
            } catch (e: Exception) {
                last = e
            }
        }
        throw Exception("基站查询失败（OpenCellID 在国内可能较慢），请重试或开 VPN再试：${last?.message}")
    }

    /**
     * 把 OpenCellID 返回的 HTTP 错误翻译成中文, 保留原文关键信息。
     * 常见: code 2 = 401 Key 不对, code 3 = 400 参数无效, code 7 = 429 当天 1000 次用完了。
     */
    private fun parseErrorDetail(code: Int, body: String): String {
        val snippet = body.take(300).replace("\n", " ")
        val lower = body.lowercase()
        return when {
            code == 401 || lower.contains("api key not known") ->
                "OpenCellID 返回 401：Key 不对（API Key not known），请检查 OpenCellID Key 是不是复制错了，或去后台 Access Tokens 重新复制"
            lower.contains("bbox too big") ->
                "OpenCellID 返回 400：查询范围太大（BBOX too big），单次最多 4 平方公里，请把半径改小再试"
            lower.contains("invalid input") || lower.contains("\"code\":3") ->
                "OpenCellID 返回 400：参数无效（Invalid input data），返回正文：$snippet"
            code == 429 || lower.contains("daily limit") ->
                "OpenCellID 返回 429：今天免费的 1000 次额度用完了（Daily limit exceeded），明天再试"
            snippet.isNotBlank() -> "OpenCellID 返回 HTTP $code：$snippet"
            else -> "OpenCellID 返回 HTTP $code"
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(a))
    }
}
