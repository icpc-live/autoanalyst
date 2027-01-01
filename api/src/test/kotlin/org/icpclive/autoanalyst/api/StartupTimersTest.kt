package org.icpclive.autoanalyst.api

import kotlin.test.Test
import kotlin.test.assertEquals

class StartupTimersTest {
    @Test
    fun targetAndFirstUpdateCanArriveInEitherOrder() {
        val timers = StartupTimers(SynchronizationConfig())
        assertEquals("initial_data", timers.phase)
        assertEquals(120_000, timers.remaining(0))
        timers.changed(90_000)
        assertEquals("rest_target", timers.phase)
        timers.targetReady(100_000)
        assertEquals("matching", timers.phase)
        assertEquals(1, timers.remaining(109_999))
        assertEquals(0, timers.remaining(110_000))
    }

    @Test
    fun independentDeadlinesStartFromTheirPrerequisites() {
        val first = StartupTimers(SynchronizationConfig())
        first.targetReady(50_000)
        assertEquals(1, first.remaining(119_999))
        assertEquals(0, first.remaining(120_000))
        first.changed(119_999)
        assertEquals(1, first.remaining(129_998))
        first.changed(129_998)
        assertEquals(0, first.remaining(139_998))

        val delayed = StartupTimers(SynchronizationConfig())
        delayed.changed(500)
        assertEquals(Long.MAX_VALUE, delayed.remaining(122_000))
        delayed.targetReady(125_000)
        assertEquals(10_000, delayed.remaining(125_000))
        assertEquals(0, delayed.remaining(135_000))
    }
}
