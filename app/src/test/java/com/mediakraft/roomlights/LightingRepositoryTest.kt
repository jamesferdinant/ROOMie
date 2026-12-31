package com.mediakraft.roomlights

import com.mediakraft.roomlights.bluetooth.ConnError
import com.mediakraft.roomlights.bluetooth.ConnState
import com.mediakraft.roomlights.data.FirmwareUpdate
import com.mediakraft.roomlights.data.LightingRepository
import com.mediakraft.roomlights.data.LogEntry
import com.mediakraft.roomlights.protocol.Crc32
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LightingRepositoryTest {
    private val stateLine = "STATE|BED=1,255,120,50,40,3000,40|DESK=1,0,120,255,60,7,20,70|VERSION=3"

    private fun TestScope.newRepo() = LightingRepository(scope = backgroundScope, clock = { testScheduler.currentTime })

    private fun TestScope.connected(): Pair<LightingRepository, FakeTransport> {
        val repo = newRepo()
        val fake = FakeTransport()
        repo.setTransport(fake)
        runCurrent()
        return repo to fake
    }

    @Test
    fun connectGivesConnectedThenSyncedAfterState() = runTest {
        val (repo, fake) = connected()
        assertEquals(ConnState.Connected, repo.connState.value)
        assertEquals(1, fake.connectCalls)

        fake.receive(stateLine)
        runCurrent()
        assertEquals(ConnState.Synced, repo.connState.value)
    }

    @Test
    fun connectSequenceIsSentAfterConnected() = runTest {
        val (_, fake) = connected()
        assertEquals(
            listOf("GET_INFO\n", "GET_CONFIG\n", "GET_STATE\n", "STREAM ON 12\n"),
            fake.written
        )
    }

    @Test
    fun sendingBedOnWritesLineWithNewline() = runTest {
        val (repo, fake) = connected()
        fake.written.clear()

        assertTrue(repo.send("BED_ON"))
        assertEquals(listOf("BED_ON\n"), fake.written)
        assertTrue(repo.logEntries.value.any { it.direction == LogEntry.Direction.SENT && it.text == "BED_ON" })
    }

    @Test
    fun stateLineUpdatesBed() = runTest {
        val (repo, fake) = connected()
        assertNull(repo.lightState.value)

        fake.receive(stateLine)
        runCurrent()
        val bed = repo.lightState.value!!.bed
        assertTrue(bed.on)
        assertEquals(255, bed.color.r)
        assertEquals(40, bed.brightness)
        assertEquals(3000, bed.fadeMs)
        assertEquals(40, bed.level)

        fake.receive("STATE|BED=0,255,120,50,40,3000,0|DESK=1,0,120,255,60,7,20,70|VERSION=3")
        runCurrent()
        assertFalse(repo.lightState.value!!.bed.on)
    }

    @Test
    fun ioExceptionGivesReconnectingThenConnectingAfter3s() = runTest {
        val (repo, fake) = connected()
        fake.receive(stateLine)
        runCurrent()

        fake.connectSucceeds = false
        fake.failWith(IOException("socket closed"))
        runCurrent()
        assertEquals(ConnState.Reconnecting(1, "socket closed"), repo.connState.value)

        advanceTimeBy(2999)
        runCurrent()
        assertTrue(repo.connState.value is ConnState.Reconnecting)
        assertEquals(1, fake.connectCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(ConnState.Connecting(2), repo.connState.value)
        assertEquals(2, fake.connectCalls)
    }

    @Test
    fun noReplyAfterGetStateGivesErrorAndKeepsAsking() = runTest {
        val (repo, fake) = connected()
        assertEquals(1, fake.written.count { it == "GET_STATE\n" })

        advanceTimeBy(4999)
        runCurrent()
        assertEquals(ConnState.Connected, repo.connState.value)

        advanceTimeBy(1)
        runCurrent()
        val state = repo.connState.value
        assertTrue(state is ConnState.Error && state.reason == ConnError.NO_REPLY)
        assertFalse("socket must stay open", fake.closed)
        assertEquals(2, fake.written.count { it == "GET_STATE\n" })

        advanceTimeBy(5000)
        runCurrent()
        assertEquals(3, fake.written.count { it == "GET_STATE\n" })

        // the light finally answers
        fake.receive(stateLine)
        runCurrent()
        assertEquals(ConnState.Synced, repo.connState.value)
    }

    @Test
    fun commandIsNotDroppedSilentlyWhenNotConnected() = runTest {
        val repo = newRepo()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.messages.collect { messages += it } }

        assertFalse(repo.send("BED_ON"))
        runCurrent()
        assertEquals(listOf("Not connected to the light"), messages)
        assertTrue(repo.logEntries.value.any { it.text == "✗ not sent: BED_ON" })

        // also while the socket is still connecting
        val fake = FakeTransport().apply { connectSucceeds = false }
        repo.setTransport(fake)
        runCurrent()
        assertFalse(repo.send("BED_ON"))
        assertTrue(fake.written.isEmpty())
    }

    @Test
    fun receivedLinesAreLoggedAndCounted() = runTest {
        val (repo, fake) = connected()
        fake.receive("PONG")
        runCurrent()
        assertTrue(repo.logEntries.value.any { it.direction == LogEntry.Direction.RECEIVED && it.text == "PONG" })
        assertEquals(1, repo.stats.value.linesIn)
        assertEquals(5L, repo.stats.value.bytesIn)
        assertEquals(4, repo.stats.value.linesOut)
    }

    @Test
    fun everyTransitionIsLogged() = runTest {
        val (repo, fake) = connected()
        fake.receive(stateLine)
        runCurrent()
        val transitions = repo.logEntries.value.filter { it.text.startsWith("state: ") }.map { it.text }
        assertEquals(
            listOf(
                "state: Disconnected → Connecting(attempt=1)",
                "state: Connecting(attempt=1) → Connected",
                "state: Connected → Synced"
            ),
            transitions
        )
    }

    /** Synced, with the connect sequence cleared from [FakeTransport.written]. */
    private fun TestScope.synced(): Pair<LightingRepository, FakeTransport> {
        val (repo, fake) = connected()
        fake.receive(stateLine)
        runCurrent()
        fake.written.clear()
        return repo to fake
    }

    @Test
    fun firmwareUpdateSendsOneBlockPerConfirmation() = runTest {
        val (repo, fake) = synced()
        val image = ByteArray(5000) { 'a'.code.toByte() }

        assertTrue(repo.startFirmwareUpdate(image))
        runCurrent()
        assertEquals(ConnState.Updating, repo.connState.value)
        assertEquals(listOf("OTA_BEGIN 5000 ${Crc32.compute(image)}\n"), fake.written)

        // nothing but image data may be written now, and no image data before READY
        assertFalse(repo.send("BED_ON"))
        advanceTimeBy(1000)
        assertEquals(1, fake.written.size)

        fake.receive("OTA|READY|4096")
        advanceTimeBy(1000)
        assertEquals(4096, fake.written.drop(1).sumOf { it.length })
        assertTrue(fake.written.drop(1).all { it.length <= LightingRepository.OTA_SLICE_BYTES })

        fake.receive("OTA|PROG|4096")
        advanceTimeBy(1000)
        assertEquals(5000, fake.written.drop(1).sumOf { it.length })
        assertEquals(FirmwareUpdate.Running(4096, 5000), repo.firmwareUpdate.value)

        fake.receive("OTA|PROG|5000")
        fake.receive("OTA|OK|REBOOTING")
        runCurrent()
        assertEquals(FirmwareUpdate.Done, repo.firmwareUpdate.value)

        // the phone did not notice the reboot by itself: reconnect
        assertEquals(1, fake.connectCalls)
        advanceTimeBy(LightingRepository.OTA_REBOOT_WAIT_MS)
        runCurrent()
        assertEquals(2, fake.connectCalls)
        assertEquals(ConnState.Connected, repo.connState.value)
    }

    @Test
    fun firmwareUpdateRejectedByTheLightGoesBackToNormal() = runTest {
        val (repo, fake) = synced()
        assertTrue(repo.startFirmwareUpdate(ByteArray(5000)))
        runCurrent()

        fake.receive("OTA|ERROR|TOO_BIG_OR_BEGIN_FAILED")
        runCurrent()
        assertEquals(FirmwareUpdate.Failed("TOO_BIG_OR_BEGIN_FAILED"), repo.firmwareUpdate.value)
        assertEquals(1, fake.written.size)

        advanceTimeBy(LightingRepository.OTA_RECOVER_MS)
        runCurrent()
        assertEquals(ConnState.Connected, repo.connState.value)
        assertTrue("GET_STATE\n" in fake.written)
        assertTrue(repo.send("BED_ON"))
    }

    @Test
    fun firmwareUpdateFailsWhenTheLightStopsConfirming() = runTest {
        val (repo, fake) = synced()
        assertTrue(repo.startFirmwareUpdate(ByteArray(5000)))
        runCurrent()
        fake.receive("OTA|READY|4096")
        advanceTimeBy(1000)

        fake.receive("OTA|ERROR|TIMEOUT")
        runCurrent()
        assertEquals(FirmwareUpdate.Failed("TIMEOUT"), repo.firmwareUpdate.value)
        assertEquals(4096, fake.written.drop(1).sumOf { it.length })
    }

    @Test
    fun firmwareUpdateFailsWhenTheLinkDrops() = runTest {
        val (repo, fake) = synced()
        assertTrue(repo.startFirmwareUpdate(ByteArray(5000)))
        runCurrent()

        fake.failWith(IOException("socket closed"))
        runCurrent()
        assertEquals(FirmwareUpdate.Failed("CONNECTION_LOST"), repo.firmwareUpdate.value)
        assertTrue(repo.connState.value is ConnState.Reconnecting)
    }

    @Test
    fun firmwareUpdateNeedsASyncedLight() = runTest {
        val (repo, fake) = connected() // connected, but the light has not answered yet
        fake.written.clear()
        assertFalse(repo.startFirmwareUpdate(ByteArray(5000)))
        runCurrent()
        assertTrue(fake.written.isEmpty())
        assertEquals(FirmwareUpdate.Idle, repo.firmwareUpdate.value)
    }

    @Test
    fun reconnectsAfterTheLightRestartsForANewStrip() = runTest {
        val (repo, fake) = synced()
        assertTrue(repo.send("STRIP_ADD 33 20 DESK"))
        fake.receive("ACK|STRIP_ADD 33 20 DESK")
        runCurrent()
        assertEquals(1, fake.connectCalls)

        advanceTimeBy(LightingRepository.STRIP_RESTART_WAIT_MS)
        runCurrent()
        assertEquals(2, fake.connectCalls)
    }

    @Test
    fun replacingTheTransportClosesTheOldOneAndIgnoresIt() = runTest {
        val (repo, old) = connected()
        val new = FakeTransport()
        repo.setTransport(new)
        runCurrent()
        assertTrue(old.closed)
        assertEquals(ConnState.Connected, repo.connState.value)

        // whatever the old transport does afterwards must not reach the UI state
        old.failWith(IOException("late failure"))
        old.receive(stateLine)
        runCurrent()
        assertEquals(ConnState.Connected, repo.connState.value)
        assertNull(repo.lightState.value)

        repo.setTransport(null)
        assertEquals(ConnState.Disconnected, repo.connState.value)
        assertTrue(new.closed)
    }
}
