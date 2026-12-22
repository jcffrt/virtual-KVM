package cc.olitec.rawkvm.relay.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTrackerTest {
    private val mac = "AA:BB:CC:00:00:01"
    private val other = "AA:BB:CC:00:00:02"

    private fun bonded(hash: Long = 7L) = SavedHost(mac, "MBPL-JCF", hash)

    @Test
    fun aComputerPairedInTheWindowIsAdopted() {
        val h = HostTracker(null)
        h.setDescriptor(7L)
        h.openPairing(60_000, now = 0)
        assertTrue(h.status(1_000).pairing)
        assertTrue(h.onPaired(mac, "MBPL-JCF", now = 5_000))
        assertEquals(bonded(), h.saved)
        assertTrue(h.takeDirty())
        assertFalse(h.takeDirty())
        assertFalse(h.status(5_000).pairing)
        assertTrue(h.onConnected(mac))
        assertTrue(h.canSend())
    }

    @Test
    fun aDevicePairedOutsideTheWindowIsIgnored() {
        val h = HostTracker(null)
        h.setDescriptor(7L)
        assertFalse(h.onPaired(other, "Buds", now = 0))
        h.openPairing(60_000, now = 0)
        assertFalse(h.onPaired(other, "Buds", now = 60_000))
        assertNull(h.saved)
        assertFalse(h.onConnected(other))
        assertFalse(h.canSend())
        assertFalse(h.takeDirty())
    }

    @Test
    fun closingTheWindowStopsAdoption() {
        val h = HostTracker(null)
        h.setDescriptor(7L)
        h.openPairing(60_000, now = 0)
        h.closePairing()
        assertFalse(h.status(1).pairing)
        assertFalse(h.onPaired(mac, "x", now = 1))
    }

    @Test
    fun withoutADescriptorNothingIsAdopted() {
        val h = HostTracker(null)
        h.openPairing(60_000, now = 0)
        assertFalse(h.onPaired(mac, "x", now = 1))
        assertNull(h.saved)
    }

    @Test
    fun pairingAnotherComputerReplacesTheFirst() {
        val h = HostTracker(bonded())
        h.setDescriptor(7L)
        assertTrue(h.onConnected(mac))
        h.openPairing(60_000, now = 0)
        assertTrue(h.onPaired(other, "PC", now = 1))
        assertEquals(SavedHost(other, "PC", 7L), h.saved)
        assertFalse(h.canSend(), "the connection was the old computer's")
        assertFalse(h.onConnected(mac))
        assertTrue(h.onConnected(other))
    }

    @Test
    fun pairingTheSameComputerAgainKeepsItsConnection() {
        val h = HostTracker(bonded(hash = 1L))
        h.setDescriptor(7L)
        assertTrue(h.onConnected(mac))
        assertFalse(h.canSend())
        h.openPairing(60_000, now = 0)
        assertTrue(h.onPaired(mac, "MBPL-JCF", now = 1))
        assertTrue(h.canSend())
    }

    @Test
    fun anotherDescriptorHoldsInputUntilPairedAgain() {
        val h = HostTracker(bonded(hash = 1L))
        assertFalse(h.status(0).repairNeeded, "unknown while there is no dongle")
        h.setDescriptor(7L)
        assertTrue(h.onConnected(mac))
        assertTrue(h.status(0).repairNeeded)
        assertFalse(h.canSend())
        h.setDescriptor(1L)
        assertFalse(h.status(0).repairNeeded)
        assertTrue(h.canSend())
    }

    @Test
    fun forgetClearsEverything() {
        val h = HostTracker(bonded())
        h.setDescriptor(7L)
        h.onConnected(mac)
        h.forget()
        assertNull(h.saved)
        assertTrue(h.takeDirty())
        assertFalse(h.canSend())
        assertNull(h.reconnectDue(0))
        h.forget()
        assertFalse(h.takeDirty(), "nothing to forget")
    }

    @Test
    fun aDisconnectionOfAnotherDeviceIsIgnored() {
        val h = HostTracker(bonded())
        h.setDescriptor(7L)
        h.onConnected(mac)
        h.onDisconnected(other, now = 0)
        assertTrue(h.canSend())
        h.onDisconnected(mac, now = 0)
        assertFalse(h.canSend())
    }

    @Test
    fun reconnectsWithBackoff() {
        val h = HostTracker(bonded())
        assertNull(h.reconnectDue(0), "not before the profile is registered")
        h.setDescriptor(7L)
        assertEquals(mac, h.reconnectDue(0), "at once after a start")
        var t = 0L
        for (step in listOf(1L, 2L, 5L, 10L, 30L, 60L, 60L)) {
            val due = t + step * 1_000
            assertNull(h.reconnectDue(due - 1), "step $step")
            assertEquals(mac, h.reconnectDue(due), "step $step")
            t = due
        }
        h.onConnected(mac)
        assertNull(h.reconnectDue(t + 1_000_000))
        h.onDisconnected(mac, now = 2_000_000)
        assertNull(h.reconnectDue(2_000_999))
        assertEquals(mac, h.reconnectDue(2_001_000), "1 s after losing it")
        assertNull(h.reconnectDue(2_001_999))
        assertEquals(mac, h.reconnectDue(2_002_000), "and the backoff starts over")
    }

    @Test
    fun noReconnectionWhilePairing() {
        val h = HostTracker(bonded())
        h.setDescriptor(7L)
        h.openPairing(60_000, now = 0)
        assertNull(h.reconnectDue(59_999))
        assertEquals(mac, h.reconnectDue(60_000))
    }

    @Test
    fun statusShowsTheNameOrTheAddress() {
        assertEquals("MBPL-JCF", HostTracker(bonded()).status(0).computer)
        assertEquals(mac, HostTracker(SavedHost(mac, "", 1L)).status(0).computer)
        assertNull(HostTracker(null).status(0).computer)
    }
}
