package com.vincenthzr.locationspoofer.utils

import org.junit.Assert.*
import org.junit.Test

class VisibleCellsTest {
    @Test fun capsPoolAndUsesKnownDistanceRatherThanInputOrder() {
        val pool=(0..99).map { VisibleCells.Candidate("id-$it",-80,false,(100-it).toDouble()) }
        val selected=VisibleCells.select(pool)
        assertEquals(12,selected.size)
        assertEquals((99 downTo 88).toList(),selected)
        assertTrue(pool.none { it.registered })
    }
    @Test fun preservesAnExplicitServingCellOutsideTheNearestSubset() {
        val pool=(0..99).map { VisibleCells.Candidate("id-$it",-80,it==0,(100-it).toDouble()) }
        assertEquals(listOf(0)+(99 downTo 89),VisibleCells.select(pool))
    }
    @Test fun deduplicatesIdentityAndChoosesOneOfMultipleServingRecords() {
        val pool=listOf(VisibleCells.Candidate("a",-80,true,20.0),VisibleCells.Candidate("a",-70,false,10.0),
            VisibleCells.Candidate("b",-90,true,30.0))
        assertEquals(listOf(0,2),VisibleCells.select(pool))
    }
    @Test fun unknownDistancesUseSignalOrderAndStableIdentityTies() {
        val pool=listOf(VisibleCells.Candidate("z",-90,false),VisibleCells.Candidate("b",-70,false),VisibleCells.Candidate("a",-70,false))
        assertEquals(listOf(2,1,0),VisibleCells.select(pool))
    }
    @Test fun unavailableDistanceDoesNotPoisonRanking() {
        assertEquals(listOf(0),VisibleCells.select(listOf(VisibleCells.Candidate("a",-70,false,Double.NaN))))
        assertTrue(VisibleCells.select(emptyList()).isEmpty())
    }
    @Test fun filterRealisticIndicesMatchesSimCarrierAndSingleRadioGeneration() {
        val cells = listOf(
            VisibleCells.CellScopeMeta("LTE", 460, 11, false, -75),   // CT closer/stronger
            VisibleCells.CellScopeMeta("LTE", 460, 0, false, -85),    // CMCC
            VisibleCells.CellScopeMeta("LTE", 460, 0, false, -92),    // CMCC neighbor
            VisibleCells.CellScopeMeta("WCDMA", 460, 0, false, -70),  // CMCC legacy 3G
            VisibleCells.CellScopeMeta("LTE", 460, 1, false, -80),    // CU
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -88)    // CBN
        )
        // SIM is China Mobile (46002): must pick only CMCC LTE (indices 1, 2), excluding CT/CU/CBN/WCDMA.
        assertEquals(listOf(1, 2), VisibleCells.filterRealisticIndices(cells, listOf(460 to 2, 460 to 15)))
        // SIM is China Telecom (46011): must pick only CT LTE (index 0).
        assertEquals(listOf(0), VisibleCells.filterRealisticIndices(cells, listOf(460 to 11)))
        // SIM is China Broadnet (46015) with only 1 sparse tower (<4): supplements with shared CMCC LTE (indices 5, 1, 2), never CT/CU/WCDMA.
        assertEquals(listOf(5, 1, 2), VisibleCells.filterRealisticIndices(cells, listOf(460 to 15)))
    }
    @Test fun filterRealisticIndicesKeepsPureCbnWhenDenseAndStrongOrSupplementsWhenWeak() {
        val denseStrong = listOf(
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -110),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -115),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -118),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -120),
            VisibleCells.CellScopeMeta("LTE", 460, 0, false, -95),
            VisibleCells.CellScopeMeta("LTE", 460, 11, false, -85)
        )
        assertEquals(listOf(0, 1, 2, 3), VisibleCells.filterRealisticIndices(denseStrong, listOf(460 to 15)))

        val denseButFarWeak = listOf(
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -130),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -132),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -133),
            VisibleCells.CellScopeMeta("LTE", 460, 15, false, -135),
            VisibleCells.CellScopeMeta("LTE", 460, 0, false, -105),
            VisibleCells.CellScopeMeta("LTE", 460, 1, false, -90)
        )
        assertEquals(listOf(0, 1, 2, 3, 4), VisibleCells.filterRealisticIndices(denseButFarWeak, listOf(460 to 15)))
    }
    @Test fun filterRealisticIndicesFallsBackToSingleCoherentCarrierWhenSimNotInPool() {
        val cells = listOf(
            VisibleCells.CellScopeMeta("LTE", 460, 11, false, -80),
            VisibleCells.CellScopeMeta("LTE", 460, 11, false, -90),
            VisibleCells.CellScopeMeta("LTE", 460, 1, false, -85)
        )
        assertEquals(listOf(0, 1), VisibleCells.filterRealisticIndices(cells, listOf(460 to 2)))
    }
    @Test fun filterRealisticIndicesPrefersNrOverLteForSameSimCarrier() {
        val cells = listOf(
            VisibleCells.CellScopeMeta("LTE", 460, 0, false, -75),
            VisibleCells.CellScopeMeta("NR", 460, 0, false, -85),
            VisibleCells.CellScopeMeta("NR", 460, 0, false, -90)
        )
        assertEquals(listOf(1, 2), VisibleCells.filterRealisticIndices(cells, listOf(460 to 2)))
    }
}
