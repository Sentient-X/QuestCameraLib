package com.samusynth.questcamera.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposureFrameSelectorTest {
    @Test
    fun selectsFreshExposuresFromFiftyHertzSourceAtThirtyHertz() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        val selected = (0..100)
            .map { 1_000_000_000L + it * 20_000_000L }
            .filter(selector::select)

        val quality = requireNotNull(selector.qualityOrNull())

        assertEquals(61, selected.size)
        assertEquals(61L, quality.frameCount)
        assertEquals(30.0, quality.meanRateHz, 0.001)
        assertEquals(40_000_000L, quality.maxGapNs)
    }

    @Test
    fun twoSelectorsOnTheSharedLatticeSelectIdenticalTimestamps() {
        // Quest 3S at [60,60]: both cameras on one 20 ms lattice, identical
        // SENSOR_TIMESTAMPs. Each eye owns its own selector; both must agree.
        val lattice = twentyMillisecondLattice(originNs = 7_654_321_000L, count = 501)
        val leftEye = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        val rightEye = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)

        val leftSelected = lattice.filter(leftEye::select)
        val rightSelected = lattice.filter(rightEye::select)

        assertEquals(leftSelected, rightSelected)
        // 10 s of lattice crosses exactly 300 bin edges wherever it starts.
        assertEquals(301, leftSelected.size)
    }

    @Test
    fun selectsThreeOfFiveLatticeSlotsWithTwentyFortyFortyGapsAtThirtyHertz() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        val selected = twentyMillisecondLattice(originNs = 1_000_000_000L, count = 501)
            .filter(selector::select)
        val gaps = selected.zipWithNext { earlier, later -> later - earlier }

        assertEquals(301, selected.size)
        assertEquals(setOf(20_000_000L, 40_000_000L), gaps.toSet())
        // Every consecutive triple of gaps is one 100 ms cycle: 20 + 40 + 40.
        gaps.windowed(size = 3, step = 3).forEach { cycle ->
            assertEquals(cycle.toString(), 100_000_000L, cycle.sum())
            assertEquals(cycle.toString(), listOf(20_000_000L, 40_000_000L, 40_000_000L), cycle.sorted())
        }
        assertEquals(30.0, requireNotNull(selector.qualityOrNull()).meanRateHz, 0.001)
    }

    @Test
    fun selectorStartedMidLatticePicksTheSameAbsoluteSlotsAsOneStartedAtTheOrigin() {
        val lattice = twentyMillisecondLattice(originNs = 1_000_000_000L, count = 200)
        val fromOrigin = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        val originSelected = lattice.filter(fromOrigin::select)

        for (startSlot in 1 until 10) {
            val lateStarter = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
            val lateSelected = lattice.drop(startSlot).filter(lateStarter::select)

            // The first frame after start is always taken (a recording begins
            // mid-bin without knowing it); every later pick is the absolute
            // grid's, exactly as chosen from the origin.
            assertEquals(lattice[startSlot], lateSelected.first())
            assertEquals(
                "start slot $startSlot",
                originSelected.filter { it > lateSelected.first() },
                lateSelected.drop(1),
            )
        }
    }

    @Test
    fun exposesTheNominalGridPeriod() {
        assertEquals(33_333_333L, ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60).gridPeriodNs)
    }

    @Test
    fun passesEveryFreshExposureFromRequestedThirtyHertzSource() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 30)
        val timestamps = listOf(
            1_000_000_000L,
            1_020_000_000L,
            1_060_000_000L,
            1_100_000_000L,
            1_120_000_000L,
            1_160_000_000L,
        )

        assertEquals(timestamps, timestamps.filter(selector::select))
        assertEquals(40_000_000L, requireNotNull(selector.qualityOrNull()).maxGapNs)
    }

    @Test
    fun pairedSelectorsKeepTheirModeAfterDifferentSimulatedHistories() {
        val left = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        val right = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        // Simulate the Rig 17 rates with 60 samples spanning 108 and 59 intervals.
        val history = twentyMillisecondLattice(originNs = 1_000_000_000L, count = 109)
        (history.take(30) + history.takeLast(30)).forEach { left.select(it) }
        history.takeLast(60).forEach { right.select(it) }
        left.reset()
        right.reset()

        val frames = twentyMillisecondLattice(originNs = 4_000_000_000L, count = 50)
        assertEquals("absolute_grid", left.selectionMode)
        assertEquals(left.selectionMode, right.selectionMode)
        val selected = frames.filter(left::select)
        assertEquals(30, selected.size)
        assertEquals(selected, frames.filter(right::select))
    }

    @Test
    fun requestedRateControlsBothReportedModeAndSelectionAtTheBoundary() {
        val frames = twentyMillisecondLattice(originNs = 1_000_000_000L, count = 50)
        for (maximum in listOf(35, 36)) {
            val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = maximum)
            assertEquals(if (maximum == 35) "pass_through" else "absolute_grid", selector.selectionMode)
            assertEquals(if (maximum == 35) 50 else 30, frames.count(selector::select))
        }
    }

    @Test
    fun rejectsInvalidSourceRate() {
        assertThrows(IllegalArgumentException::class.java) {
            ExposureFrameSelector(frameRate = 30, requestedMaxFps = 0)
        }
    }

    @Test
    fun repeatedSourceCallbacksNeverProduceDuplicateOutput() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)

        assertTrue(selector.select(1_000_000_000L))
        assertFalse(selector.select(1_000_000_000L))
        assertFalse(selector.select(1_020_000_000L))
        assertTrue(selector.select(1_040_000_000L))
    }

    @Test
    fun reportsSlowSourceCadenceInsteadOfJudgingIt() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        (0..50)
            .map { 1_000_000_000L + it * 40_000_000L }
            .forEach(selector::select)

        val quality = requireNotNull(selector.qualityOrNull())
        assertEquals(51L, quality.frameCount)
        assertEquals(25.0, quality.meanRateHz, 0.001)
        assertEquals(40_000_000L, quality.maxGapNs)
    }

    @Test
    fun reportsExposureGapsAsMeasured() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        listOf(1_000_000_000L, 1_040_000_000L, 1_100_000_000L)
            .forEach(selector::select)

        assertEquals(60_000_000L, requireNotNull(selector.qualityOrNull()).maxGapNs)
    }

    @Test
    fun hasNoQualityBeforeTwoSelectedExposures() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        assertNull(selector.qualityOrNull())
        selector.select(1_000_000_000L)
        assertNull(selector.qualityOrNull())
    }

    @Test
    fun rejectsTimestampRegressionAsAnArgumentError() {
        val selector = ExposureFrameSelector(frameRate = 30, requestedMaxFps = 60)
        selector.select(1_000_000_000L)
        assertThrows(IllegalArgumentException::class.java) {
            selector.select(999_000_000L)
        }
    }

    /** The Quest 3S source at [60,60]: 50 fps, one SENSOR_TIMESTAMP every 20 ms. */
    private fun twentyMillisecondLattice(originNs: Long, count: Int): List<Long> =
        List(count) { originNs + it * 20_000_000L }
}
