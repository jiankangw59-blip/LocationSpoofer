package com.vincenthzr.locationspoofer.utils

import kotlin.math.pow

/** A bounded view of a source pool; indices refer to the caller's unchanged records. */
object VisibleCells {
    const val LIMIT = 12
    data class Candidate(val identity: String, val dbm: Int, val registered: Boolean, val distanceMeters: Double? = null)
    data class CellScopeMeta(val radio: String, val mcc: Int, val mnc: Int, val registered: Boolean, val dbm: Int)

    fun carrierGroup(mcc: Int, mnc: Int): String = if (mcc == 460) {
        when (mnc) {
            0, 2, 4, 7, 8 -> "460:CMCC"
            1, 6, 9 -> "460:CUCC"
            3, 5, 11 -> "460:CTCC"
            15 -> "460:CBN"
            else -> "460:$mnc"
        }
    } else "$mcc:$mnc"

    private fun radioRank(radio: String): Int = when (radio.uppercase()) {
        "NR" -> 4
        "LTE" -> 3
        "WCDMA", "UMTS", "TDSCDMA", "CDMA" -> 2
        "GSM" -> 1
        else -> 0
    }

    /**
     * Filters a multi-carrier / multi-radio cell pool down to a single realistic carrier & radio
     * matching the handset's active SIM operator(s) so `getSimOperator()`, `getNetworkOperator()`,
     * and `getAllCellInfo()` remain consistent.
     */
    fun filterRealisticIndices(
        cells: List<CellScopeMeta>,
        simOperators: List<Pair<Int, Int>>,
        hasExplicitServing: Boolean = false
    ): List<Int> {
        if (cells.isEmpty()) return emptyList()
        val explicitIdx = if (hasExplicitServing) cells.indexOfFirst { it.registered } else -1
        val registeredIndices = cells.indices.filter { cells[it].registered }
        val anchorIdx = when {
            explicitIdx >= 0 -> explicitIdx
            registeredIndices.isNotEmpty() -> registeredIndices.maxBy { cells[it].dbm }
            else -> -1
        }
        if (anchorIdx >= 0) {
            val anchor = cells[anchorIdx]
            val anchorGroup = carrierGroup(anchor.mcc, anchor.mnc)
            val anchorRadio = anchor.radio.uppercase()
            return cells.indices.filter { idx ->
                val c = cells[idx]
                c.radio.uppercase() == anchorRadio && carrierGroup(c.mcc, c.mnc) == anchorGroup
            }
        }
        // Automatic pool (no registered serving cell yet): prefer active SIM carrier group(s).
        var carrierPool: List<Int> = emptyList()
        for ((simMcc, simMnc) in simOperators) {
            val simGroup = carrierGroup(simMcc, simMnc)
            val direct = cells.indices.filter { carrierGroup(cells[it].mcc, cells[it].mnc) == simGroup }
            // China Broadnet (46015) shares 4G/5G RAN (MOCN) with China Mobile (46000/02/07).
            // When local CBN towers are missing, sparse (<4), or far/weak (<-125 dBm),
            // supplement with shared China Mobile RAN towers instead of reporting a sparse/weak cell set.
            if (simGroup == "460:CBN") {
                val shared = cells.indices.filter { carrierGroup(cells[it].mcc, cells[it].mnc) == "460:CMCC" }
                val strongestDirectDbm = direct.maxOfOrNull { cells[it].dbm } ?: Int.MIN_VALUE
                if (shared.isNotEmpty() && (direct.size < 4 || strongestDirectDbm < -125)) {
                    carrierPool = (direct + shared).distinct()
                    break
                }
            }
            if (direct.isNotEmpty()) {
                carrierPool = direct
                break
            }
        }
        if (carrierPool.isEmpty()) {
            // Fallback when target pool has no towers for the local SIM: still keep one coherent carrier.
            val best = cells.indices.maxWith(compareBy<Int> { radioRank(cells[it].radio) }.thenBy { cells[it].dbm })
            val bestGroup = carrierGroup(cells[best].mcc, cells[best].mnc)
            carrierPool = cells.indices.filter { carrierGroup(cells[it].mcc, cells[it].mnc) == bestGroup }
        }
        // Keep one coherent radio generation (prefer NR > LTE > 3G > 2G) so legacy GSM/WCDMA never mixes with LTE/NR.
        val bestRadio = carrierPool.maxWith(compareBy<Int> { radioRank(cells[it].radio) }.thenBy { cells[it].dbm })
            .let { cells[it].radio.uppercase() }
        return carrierPool.filter { cells[it].radio.uppercase() == bestRadio }
    }
    fun select(source: List<Candidate>, limit: Int = LIMIT): List<Int> {
        require(limit in 1..32)
        fun rank(index: Int): Double = source[index].distanceMeters?.takeIf { it.isFinite() && it >= 0 }
            ?: 10.0.pow((-55.0-source[index].dbm.coerceIn(-140,-40))/20.0)
        val order = compareBy<Int>(::rank).thenBy { source[it].identity }
        val unique = source.indices.groupBy { source[it].identity }.values.map { duplicates ->
            duplicates.filter { source[it].registered }.minWithOrNull(order) ?: duplicates.minWith(order)
        }
        val serving = unique.filter { source[it].registered }.minWithOrNull(order) ?: unique.minWithOrNull(order)
            ?: return emptyList()
        return listOf(serving) + unique.filter { it != serving }.sortedWith(order).take(limit-1)
    }
}
