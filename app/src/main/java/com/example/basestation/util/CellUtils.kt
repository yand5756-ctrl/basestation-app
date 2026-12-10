package com.example.basestation.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import android.telephony.gsm.GsmCellLocation
import androidx.core.content.ContextCompat
import com.example.basestation.model.CurrentCell
import kotlinx.coroutines.delay

object CellUtils {

    fun hasPhonePermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    }

    /** 系统定位总开关是否打开: Android 10+ 定位关了, allCellInfo 会直接返回空列表 */
    fun isLocationEnabled(context: Context): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            false
        }
    }

    /** 读本机当前连接的基站, 需要定位 + 电话权限。
     *
     * v1.8 之前只有一条路: TelephonyManager.allCellInfo, 列表一空就直接返回 null,
     * 没有任何兜底和重试, 所以在很多小米 / HyperOS 机型上永远读不到 (allCellInfo
     * 在定位开关关闭、刚授权还没拿到位置、基带还没上报时都会返回空列表)。
     * 现在分三层, 全部在 IO 线程, 失败时隔 1.2 秒重试, 最多 3 次:
     *  1) allCellInfo: 只取已注册 (isRegistered) 的那条, 过滤掉 ci/nci 为 0 或
     *     MAX_VALUE 的空占位身份; 没标 registered 时才取第一条有效的。
     *  2) getCellLocation() 兜底: 很多机型 allCellInfo 为空时它仍能拿到
     *     GsmCellLocation (LTE 下 cid 是 28 位 ECI, lac 是 TAC), 制式按
     *     dataNetworkType / voiceNetworkType 判断, 信号从 signalStrength 取。
     *  3) 重试: 刚授权完基带信息还没回来时第一次读空很常见, 隔 1.2 秒再读。
     * 任何一层抛异常 (SecurityException 等) 都只跳过该层, 不崩溃。
     */
    suspend fun getCurrentCell(context: Context): CurrentCell? {
        if (!hasPhonePermission(context)) return null
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        repeat(3) { attempt ->
            readOnce(tm)?.let { return it }
            if (attempt < 2) delay(1200)
        }
        return null
    }

    private fun readOnce(tm: TelephonyManager): CurrentCell? {
        try {
            val infos = tm.allCellInfo
            if (!infos.isNullOrEmpty()) {
                val registered = infos.firstOrNull { it.isRegistered }
                if (registered != null) {
                    parseCellInfo(registered, tm)?.let { return it }
                } else {
                    infos.firstNotNullOfOrNull { parseCellInfo(it, tm) }?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        try {
            readFromCellLocation(tm)?.let { return it }
        } catch (_: Exception) {
        }
        return null
    }

    private fun validDbm(dbm: Int): Int? = if (dbm == Int.MAX_VALUE) null else dbm

    /** networkOperator 是 "46000" 这种 (MCC 前 3 位 + MNC 余下位), NR 的 mccString 为空时兜底用 */
    private fun parseNetworkOperator(op: String?): Pair<Int?, Int?> {
        if (op.isNullOrBlank() || op.length < 5) return Pair(null, null)
        return Pair(op.substring(0, 3).toIntOrNull(), op.substring(3).toIntOrNull())
    }

    private fun parseCellInfo(info: CellInfo, tm: TelephonyManager): CurrentCell? {
        val dbm = validDbm(info.cellSignalStrength.dbm)
        return when (info) {
            is CellInfoLte -> {
                val id = info.cellIdentity
                val ci = if (id.ci == Int.MAX_VALUE || id.ci == 0) null else id.ci.toLong()
                if (ci == null) return null
                val tac = if (id.tac == Int.MAX_VALUE) null else id.tac
                CurrentCell("LTE", id.mcc, id.mnc, tac, ci, dbm, info.isRegistered)
            }
            is CellInfoNr -> {
                val id = info.cellIdentity as? android.telephony.CellIdentityNr
                val nci = id?.nci?.takeIf { it != Long.MAX_VALUE && it != 0L }
                if (nci == null) return null
                val tac = id?.tac?.takeIf { it != Int.MAX_VALUE }
                val (opMcc, opMnc) = parseNetworkOperator(tm.networkOperator)
                val mcc = id?.mccString?.toIntOrNull() ?: opMcc
                val mnc = id?.mncString?.toIntOrNull() ?: opMnc
                CurrentCell("NR", mcc, mnc, tac, nci, dbm, info.isRegistered)
            }
            is CellInfoGsm -> {
                val id = info.cellIdentity
                val cid = if (id.cid == Int.MAX_VALUE || id.cid == 0) null else id.cid.toLong()
                if (cid == null) return null
                val lac = if (id.lac == Int.MAX_VALUE) null else id.lac
                CurrentCell("GSM", id.mcc, id.mnc, lac, cid, dbm, info.isRegistered)
            }
            is CellInfoWcdma -> {
                val id = info.cellIdentity
                val cid = if (id.cid == Int.MAX_VALUE || id.cid == 0) null else id.cid.toLong()
                if (cid == null) return null
                val lac = if (id.lac == Int.MAX_VALUE) null else id.lac
                CurrentCell("UMTS", id.mcc, id.mnc, lac, cid, dbm, info.isRegistered)
            }
            is CellInfoCdma -> {
                val id = info.cellIdentity
                val cid = if (id.basestationId == Int.MAX_VALUE || id.basestationId == 0) null
                else id.basestationId.toLong()
                if (cid == null) return null
                CurrentCell("CDMA", null, null, id.networkId, cid, dbm, info.isRegistered)
            }
            else -> null
        }
    }

    /** getCellLocation() 兜底: 返回 GsmCellLocation, LTE 下 cid 是 28 位 ECI、lac 是 TAC */
    private fun readFromCellLocation(tm: TelephonyManager): CurrentCell? {
        val loc = try {
            @Suppress("DEPRECATION")
            tm.cellLocation
        } catch (_: Exception) {
            null
        } as? GsmCellLocation ?: return null
        val cid = loc.cid
        if (cid <= 0 || cid == Int.MAX_VALUE) return null
        val lac = if (loc.lac < 0 || loc.lac == Int.MAX_VALUE) null else loc.lac
        val (mcc, mnc) = parseNetworkOperator(tm.networkOperator)
        val radio = networkTypeToRadio(tm.dataNetworkType)
            .takeIf { it != "未知" } ?: networkTypeToRadio(tm.voiceNetworkType)
        val dbm = try {
            tm.signalStrength?.cellSignalStrengths?.firstOrNull()?.dbm
                ?.takeIf { it != Int.MAX_VALUE }
        } catch (_: Exception) {
            null
        }
        return CurrentCell(radio, mcc, mnc, lac, cid.toLong(), dbm, true)
    }

    private fun networkTypeToRadio(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSDPA -> "UMTS"
        TelephonyManager.NETWORK_TYPE_GSM,
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_EDGE -> "GSM"
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT,
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_EHRPD -> "CDMA"
        else -> "未知"
    }

    fun formatDistance(meters: Int): String {
        return if (meters < 1000) "${meters}m" else String.format("%.2fkm", meters / 1000.0)
    }
}
