package com.example.basestation.data

import com.example.basestation.BuildConfig
import com.example.basestation.model.AddressResult
import com.example.basestation.model.CellTower
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CellRepository {

    suspend fun searchAddresses(
        query: String,
        tencentKey: String = "",
        amapKey: String = ""
    ): List<AddressResult> {
        // OkHttp execute() 是阻塞调用, 必须在 IO 线程, 否则主线程会抛 NetworkOnMainThreadException
        return withContext(Dispatchers.IO) {
            GeocodingApi.searchAddress(query, tencentKey, amapKey)
        }
    }

    suspend fun searchCellsByAddress(
        address: AddressResult,
        radiusMeters: Int,
        runtimeApiKey: String = ""
    ): List<CellTower> {
        // 没填 OpenCellID Key 就直接提示填 Key, 不再返回假数据
        val key = runtimeApiKey.ifBlank { BuildConfig.OPENCELLID_API_KEY }
        if (key.isBlank() || key == "YOUR_API_KEY") {
            throw Exception("请先在设置 Key 里填 OpenCellID Key")
        }
        return withContext(Dispatchers.IO) {
            OpenCellIdApi.getCellsInArea(
                apiKey = key,
                lat = address.lat,
                lon = address.lon,
                radiusMeters = radiusMeters
            )
        }
    }
}
