package com.example.basestation.model

// ---------- 地址搜索结果 ----------
data class AddressResult(
    val displayName: String,
    val lat: Double,
    val lon: Double
)

// ---------- OpenCellID 基站 ----------
data class CellTower(
    val radio: String,      // LTE, NR, GSM, UMTS, CDMA
    val mcc: Int,           // 460 = 中国
    val mnc: Int,           // 0 移动, 1 联通, 11 电信
    val lac: Long,          // LAC / TAC
    val cid: Long,          // Cell ID
    val lat: Double,
    val lon: Double,
    val range: Int,         // 覆盖半径, 米
    val samples: Int,       // 采样数
    val distanceMeters: Int = 0 // 离搜索点的距离, App 自己算
) {
    val operator: String
        get() = when {
            mcc == 460 && mnc == 0 -> "中国移动"
            mcc == 460 && mnc == 1 -> "中国联通"
            mcc == 460 && mnc == 11 -> "中国电信"
            mcc == 460 && mnc == 3 -> "中国电信"
            mcc == 460 -> "中国 (MNC $mnc)"
            else -> "MCC $mcc / MNC $mnc"
        }
    val radioName: String
        get() = when (radio.uppercase()) {
            "LTE" -> "4G LTE"
            "NR" -> "5G NR"
            "GSM" -> "2G GSM"
            "UMTS" -> "3G UMTS"
            "CDMA" -> "CDMA"
            else -> radio
        }

    /** 制式代际: NR=5G, LTE=4G, UMTS/WCDMA=3G, GSM=2G, 其他原样 */
    val generation: String
        get() = when (radio.uppercase()) {
            "NR" -> "5G"
            "LTE" -> "4G"
            "UMTS", "WCDMA" -> "3G"
            "GSM" -> "2G"
            else -> radio.uppercase()
        }

}

// ---------- 当前连接的基站 (本机实时) ----------
data class CurrentCell(
    val radio: String,
    val mcc: Int?,
    val mnc: Int?,
    val lac: Int?,
    val cid: Long?,
    val signalDbm: Int?,
    val isRegistered: Boolean
)

data class SearchState(
    val query: String = "",
    val addresses: List<AddressResult> = emptyList(),
    val selectedAddress: AddressResult? = null,
    val towers: List<CellTower> = emptyList(),
    val radiusMeters: Int = 500,
    val isLoading: Boolean = false,
    val error: String? = null,
    val apiKey: String = "",
    val apiKeySaved: Boolean = false,
    val tencentKey: String = "",
    val tencentKeySaved: Boolean = false,
    val amapKey: String = "",
    val amapKeySaved: Boolean = false,
    /** OpenCellID 面积上限把查询框缩小后, 显示给用户的中文提示 */
    val bboxNote: String? = null,
    /** 去重后的全部基站 (制式筛选之前): 搜完全部显示, 不再筛掉任何数据 */
    val baseTowers: List<CellTower> = emptyList(),
    /** API 原始返回条数 */
    val totalTowerCount: Int = 0,
    /** 制式筛选: "全部" / "5G" / "4G" / "3G" / "2G", 默认 4G; 在去重之后再筛 */
    val genFilter: String = "4G",
    /** 去重后 (制式筛选前) 的基站条数, 计数行 "显示 X / 共 Y 个" 里的 Y */
    val filteredBaseCount: Int = 0,
)
