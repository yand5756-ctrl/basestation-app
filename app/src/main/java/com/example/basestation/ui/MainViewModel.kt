package com.example.basestation.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.basestation.data.CellRepository
import com.example.basestation.data.GeocodingApi
import com.example.basestation.data.OpenCellIdApi
import com.example.basestation.data.TowerFilter
import com.example.basestation.model.AddressResult
import com.example.basestation.model.SearchState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repo = CellRepository()
    private val prefs = application.getSharedPreferences("basestation_prefs", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        SearchState(
            apiKey = prefs.getString("opencellid_key", "") ?: "",
            apiKeySaved = !(prefs.getString("opencellid_key", "") ?: "").isBlank(),
            tencentKey = prefs.getString("tencent_key", "") ?: "",
            tencentKeySaved = !(prefs.getString("tencent_key", "") ?: "").isBlank(),
            amapKey = prefs.getString("amap_key", "") ?: "",
            amapKeySaved = !(prefs.getString("amap_key", "") ?: "").isBlank()
        )
    )
    val state = _state.asStateFlow()

    fun onQueryChange(q: String) {
        _state.update { it.copy(query = q, error = null) }
    }

    fun onApiKeyChange(key: String) {
        _state.update { it.copy(apiKey = key) }
    }

    fun onTencentKeyChange(key: String) {
        _state.update { it.copy(tencentKey = key) }
    }

    fun onAmapKeyChange(key: String) {
        _state.update { it.copy(amapKey = key) }
    }

    fun saveApiKey() {
        val key = _state.value.apiKey.trim()
        prefs.edit().putString("opencellid_key", key).apply()
        _state.update {
            it.copy(
                apiKey = key,
                apiKeySaved = key.isNotBlank(),
                error = if (key.isBlank()) "Key 为空, 已清空; 要查基站请填 OpenCellID Key" else "Key 已保存"
            )
        }
        _state.value.selectedAddress?.let { searchCells(it) }
    }

    /** 保存腾讯 / 高德 Key, 存手机里, 下次打开还在 */
    fun saveGeoKeys() {
        val tencent = _state.value.tencentKey.trim()
        val amap = _state.value.amapKey.trim()
        prefs.edit()
            .putString("tencent_key", tencent)
            .putString("amap_key", amap)
            .apply()
        _state.update {
            it.copy(
                tencentKey = tencent,
                tencentKeySaved = tencent.isNotBlank(),
                amapKey = amap,
                amapKeySaved = amap.isNotBlank(),
                error = when {
                    tencent.isBlank() && amap.isBlank() -> "两个 Key 都为空, 已清空, 将继续用 Nominatim (国内可能连不上)"
                    else -> "地图 Key 已保存, 下次搜地址优先用腾讯/高德"
                }
            )
        }
    }

    fun setRadius(meters: Int) {
        _state.update { it.copy(radiusMeters = meters) }
        _state.value.selectedAddress?.let { searchCells(it) }
    }

    /** 去重后的基础列表 (制式筛选之前): 搜完全部显示, 不筛掉任何数据 */
    private fun baseDisplayList(st: SearchState): List<com.example.basestation.model.CellTower> =
        st.baseTowers

    /** 制式筛选, 在去重之后再筛: 5G=NR, 4G=LTE, 3G=UMTS/WCDMA, 2G=GSM, 全部不过滤 */
    private fun applyGeneration(
        list: List<com.example.basestation.model.CellTower>,
        gen: String
    ): List<com.example.basestation.model.CellTower> =
        if (gen == "全部") list else list.filter { it.generation == gen }

    /** 制式筛选: 点一下只看那一代, 点全部恢复; 不重新联网, 只在已有列表上筛 */
    fun setGenFilter(gen: String) {
        _state.update { st ->
            val base = baseDisplayList(st)
            st.copy(
                genFilter = gen,
                towers = applyGeneration(base, gen),
                filteredBaseCount = base.size
            )
        }
    }

    fun searchAddress() {
        val q = _state.value.query.trim()
        if (q.isEmpty()) return
        // 2. 直接输入经纬度: 跳过地址解析
        GeocodingApi.parseLatLon(q)?.let { addr ->
            _state.update { it.copy(addresses = emptyList(), error = null) }
            selectAddress(addr)
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val list = repo.searchAddresses(
                    q,
                    tencentKey = _state.value.tencentKey,
                    amapKey = _state.value.amapKey
                )
                _state.update {
                    it.copy(
                        isLoading = false,
                        addresses = list,
                        error = if (list.isEmpty()) "没搜到这个地址, 换个写法试试, 比如加上市区" else null
                    )
                }
            } catch (e: Exception) {
                // 地址解析失败就直接显示真实报错, 不再用演示位置兜底
                _state.update { it.copy(isLoading = false, error = e.message ?: GeocodingApi.GEOCODING_FAILED_MSG) }
            }
        }
    }

    fun selectAddress(address: AddressResult) {
        _state.update { it.copy(selectedAddress = address, addresses = emptyList()) }
        searchCells(address)
    }

    private fun searchCells(address: AddressResult) {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isLoading = true, error = null,
                    towers = emptyList(), baseTowers = emptyList(),
                    totalTowerCount = 0, bboxNote = null
                )
            }
            try {
                val towers = repo.searchCellsByAddress(
                    address = address,
                    radiusMeters = _state.value.radiusMeters,
                    runtimeApiKey = _state.value.apiKey
                )
                _state.update {
                    // 搜完只去重 + 按采样数、距离排序, 全部显示, 不筛掉任何数据
                    // (低采样、CID 为 0 的也照样显示, 卡片上不写任何可信度文字)。
                    // 再按当前制式筛选 (5G/4G/3G/2G/全部) 过滤一次, 换地址/半径后筛选保持不变。
                    val filtered = TowerFilter.apply(towers)
                    val withLists = it.copy(
                        baseTowers = filtered.all,
                        totalTowerCount = filtered.totalReceived
                    )
                    val base = baseDisplayList(withLists)
                    val display = applyGeneration(base, it.genFilter)
                    withLists.copy(
                        isLoading = false,
                        towers = display,
                        filteredBaseCount = base.size,
                        bboxNote = com.example.basestation.data.OpenCellIdApi.lastBboxNote,
                        error = if (towers.isEmpty()) "这个点 ${_state.value.radiusMeters}m 内没查到基站, 把半径改大试试" else null
                    )
                }
            } catch (e: Exception) {
                // 没填 OpenCellID Key 时这里就是 "请先在设置 Key 里填 OpenCellID Key"
                _state.update {
                    it.copy(isLoading = false, error = e.message ?: "查询失败")
                }
            }
        }
    }
}
