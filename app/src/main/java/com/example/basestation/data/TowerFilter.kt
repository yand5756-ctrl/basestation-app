package com.example.basestation.data

import com.example.basestation.model.CellTower

/**
 * OpenCellID getInArea 不返回每条基站的时间戳/最后出现时间。
 * 这里只做去重 + 排序, 不筛掉任何数据: 全部基站都显示, 不再按可信度过滤。
 */
data class FilteredTowers(
    /** 去重后的全部 (按采样数降序、距离升序) */
    val all: List<CellTower>,
    /** API 原始返回条数 */
    val totalReceived: Int,
    /** 去重去掉的条数 */
    val duplicateRemoved: Int
)

object TowerFilter {
    private val bySamplesThenDistance = compareByDescending<CellTower> { it.samples }
        .thenBy { it.distanceMeters }

    fun apply(raw: List<CellTower>): FilteredTowers {
        // 去重: 同一个 (制式, MCC, MNC, LAC/TAC, CID) 只留一条,
        // 采样最多的那条, 采样相同留离得最近的
        val deduped = raw
            .groupBy { listOf(it.radio.uppercase(), it.mcc, it.mnc, it.lac, it.cid) }
            .values
            .map { group -> group.sortedWith(bySamplesThenDistance).first() }
        val all = deduped.sortedWith(bySamplesThenDistance)
        return FilteredTowers(
            all = all,
            totalReceived = raw.size,
            duplicateRemoved = raw.size - deduped.size
        )
    }
}
