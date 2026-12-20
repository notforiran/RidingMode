package com.ridemode.app.intercom.group

import com.ridemode.app.diagnostics.DiagBuffer
import com.ridemode.app.intercom.audio.IntercomTone
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.permissions.IntercomPermissionItem
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.PairingCrypto
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupIntercomTest {

    @Test
    fun advertisingPayloadRoundTripIncludesRoomIdAndRejectsMalformed() {
        val encoded = GroupProtocol.encodeAdvertising("Friday Ride", "Amin", 3, 8, roomId = 0x1234ABCD)
        val decoded = GroupProtocol.decodeAdvertising(encoded)
        assertNotNull(decoded)
        assertEquals("Friday Ride", decoded!!.groupName)
        assertEquals("Amin", decoded.hostName)
        assertEquals(3, decoded.memberCount)
        assertEquals(8, decoded.maxMembers)
        assertEquals(0x1234ABCD, decoded.roomId)
        assertNull(GroupProtocol.decodeAdvertising(byteArrayOf(0x01, 0x02)))
    }

    @Test
    fun rosterUpdateAndPeerEventRoundTripPreservesAllFlags() {
        val msg = GroupMessage.RosterUpdate(
            listOf(
                RosterEntry("00000000000000000000000000000001", "Amin", isHost = true, isMuted = false, isSpeaking = true),
                RosterEntry("00000000000000000000000000000002", "Reza", isHost = false, isMuted = true, isSpeaking = false),
                RosterEntry("00000000000000000000000000000003", "Sara", isHost = false, isMuted = false, isSpeaking = false),
            ),
        )
        val decoded = GroupProtocol.decode(GroupProtocol.encode(msg)) as? GroupMessage.RosterUpdate
        assertNotNull(decoded)
        assertEquals(3, decoded!!.members.size)
        assertTrue(decoded.members[0].isHost && decoded.members[0].isSpeaking)
        assertTrue(decoded.members[1].isMuted)
        assertEquals("Sara", decoded.members[2].displayName)

        val peerId = PairingCrypto.hexToBytes("00000000000000000000000000000002")
        val joinEv = GroupProtocol.decode(GroupProtocol.encode(GroupMessage.PeerEvent(true, peerId))) as? GroupMessage.PeerEvent
        assertNotNull(joinEv)
        assertTrue(joinEv!!.joined)
        assertTrue(peerId.contentEquals(joinEv.memberId))

        val leaveEv = GroupProtocol.decode(GroupProtocol.encode(GroupMessage.PeerEvent(false, peerId))) as? GroupMessage.PeerEvent
        assertNotNull(leaveEv)
        assertFalse(leaveEv!!.joined)
    }

    @Test
    fun audioMixerIsEchoFreeAndSoftClipsHeadroom() {
        val a = ShortArray(320) { 10_000 }
        val b = ShortArray(320) { 20_000 }
        val c = ShortArray(320) { 20_000 }
        val sources = mapOf("A" to a, "B" to b, "C" to c)

        // Rider A hears B + C = 40,000 -> smoothly soft-clipped <= 32767 (never wraps negative!).
        val mixForA = GroupAudioMixer.mixExcluding(sources, "A")!!
        assertTrue("Soft clip must stay positive below MAX_VALUE", mixForA[0] in 24_001..Short.MAX_VALUE.toInt())

        // Single-speaker level stays 1:1 untouched.
        val mixOnlyA = GroupAudioMixer.mixExcluding(mapOf("A" to a, "B" to b), "B")!!
        assertEquals(10_000.toShort(), mixOnlyA[0])

        // Only self present returns null (no self-echo!).
        assertNull(GroupAudioMixer.mixExcluding(mapOf("A" to a), "A"))
        assertTrue(GroupAudioMixer.isSpeaking(a))
        assertFalse(GroupAudioMixer.isSpeaking(ShortArray(320) { 100 }))
    }

    @Test
    fun threeRidersJoinSyncMuteHearTonesGuardRoomIdAndAutoReconnectWithoutPin() {
        var monoMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hostTr = FakeGroupTransport()
        val m1Tr = FakeGroupTransport()
        val m2Tr = FakeGroupTransport()
        val hostTones = mutableListOf<IntercomTone>()
        val m1Tones = mutableListOf<IntercomTone>()
        val m2Tones = mutableListOf<IntercomTone>()

        val host = GroupIntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { granted() },
            startForegroundService = {},
            transport = hostTr,
            localDeviceIdHexProvider = { "00000000000000000000000000000001" },
            displayNameProvider = { "Amin" },
            nowMonoMs = { monoMs },
            onTonePlayed = { hostTones.add(it) },
        )
        val m1 = GroupIntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { granted() },
            startForegroundService = {},
            transport = m1Tr,
            localDeviceIdHexProvider = { "00000000000000000000000000000002" },
            displayNameProvider = { "Reza" },
            nowMonoMs = { monoMs },
            onTonePlayed = { m1Tones.add(it) },
        )
        val m2 = GroupIntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { granted() },
            startForegroundService = {},
            transport = m2Tr,
            localDeviceIdHexProvider = { "00000000000000000000000000000003" },
            displayNameProvider = { "Sara" },
            nowMonoMs = { monoMs },
            onTonePlayed = { m2Tones.add(it) },
        )

        hostTr.onSendBytes = { ep, bytes ->
            when (ep) {
                "ep-m1" -> m1.onBytesReceived("ep-host", bytes)
                "ep-m2" -> m2.onBytesReceived("ep-host", bytes)
            }
        }
        m1Tr.onSendBytes = { _, bytes -> host.onBytesReceived("ep-m1", bytes) }
        m2Tr.onSendBytes = { _, bytes -> host.onBytesReceived("ep-m2", bytes) }

        try {
            host.createGroup("North Ride", "4321")
            host.onServiceForegroundReady()
            assertEquals(GroupMode.HOSTING, host.state.value.mode)

            val advDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < advDeadline && hostTr.lastAdvInfo == null) {
                Thread.sleep(10L)
            }
            val hostAdv = hostTr.lastAdvInfo!!
            val advInfo = GroupProtocol.decodeAdvertising(hostAdv)!!
            val discovered = DiscoveredGroup("ep-host", advInfo.groupName, advInfo.hostName, 1, 8, advInfo.roomId)

            // Member 1 joins with correct PIN
            m1.joinGroup(discovered, "4321")
            m1.onServiceForegroundReady()
            val bind1 = byteArrayOf(1, 1, 1, 1)
            host.onConnectionInitiated("ep-m1", bind1, true, hostAdv)
            m1.onConnectionInitiated("ep-host", bind1, false, hostAdv)
            host.onConnectionResult("ep-m1", true, 0)
            m1.onConnectionResult("ep-host", true, 0)
            assertEquals(GroupMode.CONNECTED, m1.state.value.mode)
            assertEquals(listOf(IntercomTone.CONNECT), hostTones)
            assertEquals(listOf(IntercomTone.CONNECT), m1Tones)

            // Advance past tone cooldown; Member 2 joins -> EVERYONE hears CONNECT chime!
            monoMs += 2_000L
            hostTones.clear(); m1Tones.clear(); m2Tones.clear()
            m2.joinGroup(discovered, "4321")
            m2.onServiceForegroundReady()
            val bind2 = byteArrayOf(2, 2, 2, 2)
            host.onConnectionInitiated("ep-m2", bind2, true, hostAdv)
            m2.onConnectionInitiated("ep-host", bind2, false, hostAdv)
            host.onConnectionResult("ep-m2", true, 0)
            m2.onConnectionResult("ep-host", true, 0)
            assertEquals(GroupMode.CONNECTED, m2.state.value.mode)
            assertEquals(listOf(IntercomTone.CONNECT), hostTones)
            assertEquals(listOf(IntercomTone.CONNECT), m1Tones)
            assertEquals(listOf(IntercomTone.CONNECT), m2Tones)

            assertEquals(3, host.state.value.members.size)
            assertEquals(3, m1.state.value.members.size)
            assertEquals(3, m2.state.value.members.size)

            // Mute propagates through Host roster to everyone
            m1.toggleMute()
            assertTrue(host.state.value.members.first { it.displayName == "Reza" }.isMuted)
            assertTrue(m2.state.value.members.first { it.displayName == "Reza" }.isMuted)

            // Transient TX stream failure must NOT drop Member 2 or Host
            host.onTxStreamFailed("ep-m2")
            m2.onTxStreamFailed("ep-host")
            assertEquals(GroupMode.HOSTING, host.state.value.mode)
            assertEquals(GroupMode.CONNECTED, m2.state.value.mode)

            // Member 1 drops out of range -> Host, Member 1, AND Member 2 ALL hear DISCONNECT tone!
            monoMs += 2_000L
            hostTones.clear(); m1Tones.clear(); m2Tones.clear()
            m1.onDisconnected("ep-host")
            host.onDisconnected("ep-m1")
            assertEquals(GroupMode.RECONNECTING, m1.state.value.mode)
            assertEquals(GroupMode.CONNECTED, m2.state.value.mode)
            assertEquals(listOf(IntercomTone.DISCONNECT), hostTones)
            assertEquals(listOf(IntercomTone.DISCONNECT), m1Tones)
            assertEquals(listOf(IntercomTone.DISCONNECT), m2Tones)

            // Impostor group with same name "North Ride" but different roomId MUST be ignored!
            val impostorAdv = GroupProtocol.encodeAdvertising("North Ride", "Other", 1, 8, roomId = advInfo.roomId xor 0x5555)
            m1.onGroupFound("ep-impostor", impostorAdv)
            assertFalse(m1Tr.requestedEndpoints.contains("ep-impostor"))

            // Real host returns -> Member 1 reconnects WITHOUT PIN and everyone hears CONNECT tone!
            monoMs += 2_000L
            hostTones.clear(); m1Tones.clear(); m2Tones.clear()
            m1.onGroupFound("ep-host", hostAdv)
            assertTrue(m1Tr.requestedEndpoints.contains("ep-host"))
            val bind1r = byteArrayOf(3, 3, 3, 3)
            host.onConnectionInitiated("ep-m1", bind1r, true, hostAdv)
            m1.onConnectionInitiated("ep-host", bind1r, false, hostAdv)
            host.onConnectionResult("ep-m1", true, 0)
            m1.onConnectionResult("ep-host", true, 0)
            assertEquals(GroupMode.CONNECTED, m1.state.value.mode)
            assertEquals(3, host.state.value.members.size)
            assertEquals(listOf(IntercomTone.CONNECT), hostTones)
            assertEquals(listOf(IntercomTone.CONNECT), m1Tones)
            assertEquals(listOf(IntercomTone.CONNECT), m2Tones)

            // Host ending group ends everyone cleanly
            host.leaveOrEndGroup()
            assertEquals(GroupMode.IDLE, host.state.value.mode)
            assertEquals(GroupMode.IDLE, m1.state.value.mode)
            assertEquals(GroupMode.IDLE, m2.state.value.mode)
        } finally {
            host.leaveOrEndGroup()
            m1.leaveOrEndGroup()
            m2.leaveOrEndGroup()
            scope.cancel()
        }
    }

    @Test
    fun hostDefersAdvertisingRestartWhilePeerHandshakeIsPending() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hostTr = FakeGroupTransport()
        val m1Tr = FakeGroupTransport()
        val host = GroupIntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { granted() },
            startForegroundService = {},
            transport = hostTr,
            localDeviceIdHexProvider = { "00000000000000000000000000000001" },
            displayNameProvider = { "Amin" },
        )
        val m1 = GroupIntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { granted() },
            startForegroundService = {},
            transport = m1Tr,
            localDeviceIdHexProvider = { "00000000000000000000000000000002" },
            displayNameProvider = { "Reza" },
        )
        hostTr.onSendBytes = { _, bytes -> m1.onBytesReceived("ep-host", bytes) }
        m1Tr.onSendBytes = { _, bytes -> host.onBytesReceived("ep-m1", bytes) }

        try {
            host.createGroup("Alpha", "1234")
            host.onServiceForegroundReady()
            val advDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < advDeadline && hostTr.lastAdvInfo == null) {
                Thread.sleep(10L)
            }
            val adv = hostTr.lastAdvInfo!!
            val info = GroupProtocol.decodeAdvertising(adv)!!
            val advCountBeforeJoin = hostTr.advStartCount

            // Start M1 AND M2 handshakes simultaneously.
            m1.joinGroup(DiscoveredGroup("ep-host", info.groupName, info.hostName, 1, 8, info.roomId), "1234")
            host.onConnectionInitiated("ep-m1", byteArrayOf(1, 2), true, adv)
            host.onConnectionInitiated("ep-m2", byteArrayOf(3, 4), true, adv) // stays pending!
            m1.onConnectionInitiated("ep-host", byteArrayOf(1, 2), false, adv)
            host.onConnectionResult("ep-m1", true, 0)
            m1.onConnectionResult("ep-host", true, 0)

            // Because ep-m2 is still pending auth, Host MUST NOT restart advertising mid-handshake!
            assertEquals(advCountBeforeJoin, hostTr.advStartCount)

            // Once ep-m2 finishes (fails/disconnects), deferred advertising refresh runs cleanly.
            host.onDisconnected("ep-m2")
            assertEquals(advCountBeforeJoin + 1, hostTr.advStartCount)
        } finally {
            host.leaveOrEndGroup()
            m1.leaveOrEndGroup()
            scope.cancel()
        }
    }

    private fun granted() = IntercomPreconditions(
        permissions = listOf(IntercomPermissionItem("android.permission.RECORD_AUDIO", "Mic", "", true)),
        locationEnabled = true,
        bluetoothEnabled = true,
        playServicesOk = true,
        earbudsConnected = true,
    )

    private class FakeGroupTransport : GroupTransport {
        @Volatile var lastAdvInfo: ByteArray? = null
        @Volatile var advStartCount: Int = 0
        val requestedEndpoints = mutableListOf<String>()
        var onSendBytes: ((String, ByteArray) -> Unit)? = null

        override fun setListener(listener: GroupTransportListener?) = Unit
        override fun startAdvertising(endpointInfo: ByteArray, onResult: (Boolean) -> Unit) {
            advStartCount++
            lastAdvInfo = endpointInfo
            onResult(true)
        }
        override fun stopAdvertising() = Unit
        override fun startDiscovery(onResult: (Boolean) -> Unit) = onResult(true)
        override fun stopDiscovery() = Unit
        override fun requestConnection(localEndpointInfo: ByteArray, remoteEndpointId: String, onResult: (Boolean) -> Unit) {
            requestedEndpoints.add(remoteEndpointId)
            onResult(true)
        }
        override fun acceptConnection(endpointId: String) = Unit
        override fun rejectConnection(endpointId: String) = Unit
        override fun disconnectFromEndpoint(endpointId: String) = Unit
        override fun stopAllEndpoints() = Unit
        override fun sendBytes(endpointId: String, bytes: ByteArray) { onSendBytes?.invoke(endpointId, bytes) }
        override fun sendStream(endpointId: String, stream: InputStream) { runCatching { stream.close() } }
    }
}
