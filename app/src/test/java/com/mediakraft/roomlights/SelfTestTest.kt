package com.mediakraft.roomlights

import com.mediakraft.roomlights.bluetooth.DemoTransport
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.data.SelfTest
import com.mediakraft.roomlights.data.SelfTestStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class SelfTestTest {

    @Test
    fun allStepsPassAgainstTheDemoLightAndStateIsRestored() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        repo.setTransport(DemoTransport(backgroundScope, Random(1)))
        advanceTimeBy(1000)
        // a state that differs from what the test leaves behind
        repo.send("MOOD_OFF") // whatever an earlier test left playing
        repo.send("DESK_COLOR 9 8 7")
        repo.send("DESK_BRIGHTNESS 33")
        repo.send("BED_COLOR 1 2 3")
        advanceTimeBy(1000)
        val before = repo.lightState.value!!
        assertEquals(33, before.desk.brightness)

        val selfTest = SelfTest(repo, clock = { testScheduler.currentTime })
        val job = launch { selfTest.run() }
        advanceUntilIdle()
        assertTrue(job.isCompleted)

        val failed = selfTest.steps.value.filter { it.status != SelfTestStep.Status.PASS }
        assertTrue("failed steps: $failed", failed.isEmpty())
        assertEquals(11, selfTest.steps.value.size)
        assertTrue(selfTest.report("Demo").endsWith("11 / 11 passed"))

        advanceTimeBy(5000)
        runCurrent()
        val after = repo.lightState.value!!
        assertEquals(before.bed.copy(level = after.bed.level), after.bed)
        assertEquals(before.desk, after.desk)
    }

    @Test
    fun everyStepFailsWhenNothingIsConnected() = runTest {
        val repo = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })
        val selfTest = SelfTest(repo, clock = { testScheduler.currentTime })
        val job = launch { selfTest.run() }
        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertTrue(selfTest.steps.value.all { it.status == SelfTestStep.Status.FAIL })
        assertFalse(selfTest.running.value)
    }
}
