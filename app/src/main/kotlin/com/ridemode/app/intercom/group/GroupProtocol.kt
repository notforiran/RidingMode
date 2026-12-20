package com.ridemode.app.intercom.group

import com.ridemode.app.intercom.security.PairingCrypto
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class GroupRejectReason(val code: Byte) {
    WRONG_PIN(1),
    GROUP_FULL(2),
    BAD_RECONNECT(3),
    LOCKOUT_WAIT(4),
    PROTOCOL_ERROR(5);

    companion object {
        fun fromCode(code: Byte): GroupRejectReason? = entries.firstOrNull { it.code == code }
    }
}

data class GroupAdvertisingInfo(
    val groupName: String,
    val hostName: String,
    val memberCount: Int,
    val maxMembers: Int,
    val roomId: Int = 0,
)

data class RosterEntry(
    val memberIdHex: String,
    val displayName: String,
    val isHost: Boolean,
    val isMuted: Boolean,
    val isSpeaking: Boolean,
)

sealed class GroupMessage {
    data class HostChallenge(
        val groupName: String,
        val hostId: ByteArray,
        val hostName: String,
        val hostNonce: ByteArray,
        val salt: ByteArray,
    ) : GroupMessage()

    data class MemberJoin(
        val isReconnect: Boolean,
        val memberId: ByteArray,
        val memberName: String,
        val memberNonce: ByteArray,
        val mac: ByteArray,
    ) : GroupMessage()

    data class JoinAccepted(
        val groupName: String,
        val hostId: ByteArray,
        val hostName: String,
        val hostProof: ByteArray,
    ) : GroupMessage()

    data class Reject(val reason: GroupRejectReason) : GroupMessage()
    data class RosterUpdate(val members: List<RosterEntry>) : GroupMessage()
    data class Heartbeat(val seq: Int, val muted: Boolean) : GroupMessage()
    data class MuteState(val muted: Boolean) : GroupMessage()
    data class PeerEvent(val joined: Boolean, val memberId: ByteArray) : GroupMessage()
    data object GroupEnd : GroupMessage()
}

/**
 * Compact binary protocol + advertising codec for Group Intercom (Nearby `P2P_STAR`).
 * Zero plaintext passwords or group keys are ever transmitted on the wire.
 */
object GroupProtocol {
    const val ADV_VERSION: Byte = 0x48 // 'H' (includes 4-byte roomId)
    const val MAX_NAME_BYTES = 24
    const val MAX_GROUP_NAME_BYTES = 24

    private const val TAG_HOST_CHALLENGE: Byte = 0x01
    private const val TAG_MEMBER_JOIN: Byte = 0x02
    private const val TAG_JOIN_ACCEPTED: Byte = 0x03
    private const val TAG_REJECT: Byte = 0x04
    private const val TAG_ROSTER: Byte = 0x10
    private const val TAG_HB: Byte = 0x11
    private const val TAG_MUTE: Byte = 0x12
    private const val TAG_GROUP_END: Byte = 0x13
    private const val TAG_PEER_EVENT: Byte = 0x14

    private const val ID_LEN = PairingCrypto.DEVICE_ID_BYTES
    private const val NONCE_LEN = PairingCrypto.NONCE_BYTES
    private const val SALT_LEN = PairingCrypto.SALT_BYTES
    private const val MAC_LEN = 32

    fun encodeAdvertising(
        groupName: String,
        hostName: String,
        memberCount: Int,
        maxMembers: Int,
        roomId: Int = 0,
    ): ByteArray {
        val gBytes = groupName.trim().ifEmpty { "Ride Group" }.take(16).toByteArray(Charsets.UTF_8).let {
            if (it.size > MAX_GROUP_NAME_BYTES) it.copyOf(MAX_GROUP_NAME_BYTES) else it
        }
        val hBytes = hostName.trim().ifEmpty { "Host" }.take(16).toByteArray(Charsets.UTF_8).let {
            if (it.size > MAX_NAME_BYTES) it.copyOf(MAX_NAME_BYTES) else it
        }
        val buf = ByteBuffer.allocate(1 + 4 + 1 + gBytes.size + 1 + hBytes.size + 2)
            .order(ByteOrder.BIG_ENDIAN)
        buf.put(ADV_VERSION)
        buf.putInt(roomId)
        buf.put(gBytes.size.toByte())
        buf.put(gBytes)
        buf.put(hBytes.size.toByte())
        buf.put(hBytes)
        buf.put(memberCount.coerceIn(0, 255).toByte())
        buf.put(maxMembers.coerceIn(2, 255).toByte())
        return buf.array()
    }

    fun decodeAdvertising(bytes: ByteArray): GroupAdvertisingInfo? {
        if (bytes.size < 9 || bytes[0] != ADV_VERSION) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.get()
        val roomId = buf.int
        val gLen = buf.get().toInt() and 0xFF
        if (gLen > MAX_GROUP_NAME_BYTES || buf.remaining() < gLen + 1) return null
        val gBytes = ByteArray(gLen).also { buf.get(it) }
        val hLen = buf.get().toInt() and 0xFF
        if (hLen > MAX_NAME_BYTES || buf.remaining() != hLen + 2) return null
        val hBytes = ByteArray(hLen).also { buf.get(it) }
        val count = buf.get().toInt() and 0xFF
        val max = buf.get().toInt() and 0xFF
        if (max < 2) return null
        return GroupAdvertisingInfo(
            groupName = String(gBytes, Charsets.UTF_8).trim().ifEmpty { "Ride Group" },
            hostName = String(hBytes, Charsets.UTF_8).trim().ifEmpty { "Host" },
            memberCount = count,
            maxMembers = max,
            roomId = roomId,
        )
    }

    fun computeMemberJoinMac(
        key: ByteArray,
        memberId: ByteArray,
        hostId: ByteArray,
        memberNonce: ByteArray,
        hostNonce: ByteArray,
        authBind: ByteArray,
        isReconnect: Boolean,
    ): ByteArray {
        val tag = if (isReconnect) "G-R-M" else "G-P-M"
        val data = concat(tag.toByteArray(Charsets.US_ASCII), memberId, hostId, memberNonce, hostNonce, authBind)
        return PairingCrypto.hmacSha256(key, data)
    }

    fun computeHostAcceptMac(
        key: ByteArray,
        hostId: ByteArray,
        memberId: ByteArray,
        hostNonce: ByteArray,
        memberNonce: ByteArray,
        authBind: ByteArray,
        isReconnect: Boolean,
    ): ByteArray {
        val tag = if (isReconnect) "G-R-H" else "G-P-H"
        val data = concat(tag.toByteArray(Charsets.US_ASCII), hostId, memberId, hostNonce, memberNonce, authBind)
        return PairingCrypto.hmacSha256(key, data)
    }

    fun deriveGroupReconnectKey(
        k0: ByteArray,
        memberId: ByteArray,
        hostId: ByteArray,
        memberNonce: ByteArray,
        hostNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val salt = concat(memberNonce, hostNonce)
        val prk = PairingCrypto.hmacSha256(salt, k0)
        return try {
            val info = concat("grpKey".toByteArray(Charsets.US_ASCII), memberId, hostId, authBind, byteArrayOf(0x01))
            PairingCrypto.hmacSha256(prk, info)
        } finally {
            PairingCrypto.wipe(prk)
        }
    }

    fun encode(msg: GroupMessage): ByteArray = when (msg) {
        is GroupMessage.HostChallenge -> {
            val gBytes = msg.groupName.take(16).toByteArray(Charsets.UTF_8)
            val hBytes = msg.hostName.take(16).toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(
                1 + 1 + gBytes.size + ID_LEN + 1 + hBytes.size + NONCE_LEN + 1 + msg.salt.size,
            ).order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_HOST_CHALLENGE)
            buf.put(gBytes.size.toByte()).put(gBytes)
            buf.put(msg.hostId)
            buf.put(hBytes.size.toByte()).put(hBytes)
            buf.put(msg.hostNonce)
            buf.put(msg.salt.size.toByte()).put(msg.salt)
            buf.array()
        }
        is GroupMessage.MemberJoin -> {
            val nBytes = msg.memberName.take(16).toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(1 + 1 + ID_LEN + 1 + nBytes.size + NONCE_LEN + MAC_LEN)
                .order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_MEMBER_JOIN)
            buf.put(if (msg.isReconnect) 1 else 0)
            buf.put(msg.memberId)
            buf.put(nBytes.size.toByte()).put(nBytes)
            buf.put(msg.memberNonce)
            buf.put(msg.mac)
            buf.array()
        }
        is GroupMessage.JoinAccepted -> {
            val gBytes = msg.groupName.take(16).toByteArray(Charsets.UTF_8)
            val hBytes = msg.hostName.take(16).toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(1 + 1 + gBytes.size + ID_LEN + 1 + hBytes.size + MAC_LEN)
                .order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_JOIN_ACCEPTED)
            buf.put(gBytes.size.toByte()).put(gBytes)
            buf.put(msg.hostId)
            buf.put(hBytes.size.toByte()).put(hBytes)
            buf.put(msg.hostProof)
            buf.array()
        }
        is GroupMessage.Reject -> byteArrayOf(TAG_REJECT, msg.reason.code)
        is GroupMessage.RosterUpdate -> {
            val encodedMembers = msg.members.map { m ->
                val idBytes = PairingCrypto.hexToBytes(m.memberIdHex)
                val nameBytes = m.displayName.take(16).toByteArray(Charsets.UTF_8)
                Triple(m, idBytes, nameBytes)
            }
            val total = 2 + encodedMembers.sumOf { 16 + 1 + it.third.size + 1 }
            val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_ROSTER)
            buf.put(encodedMembers.size.coerceAtMost(32).toByte())
            for ((m, idBytes, nameBytes) in encodedMembers.take(32)) {
                buf.put(idBytes)
                buf.put(nameBytes.size.toByte()).put(nameBytes)
                var flags = 0
                if (m.isHost) flags = flags or 0x01
                if (m.isMuted) flags = flags or 0x02
                if (m.isSpeaking) flags = flags or 0x04
                buf.put(flags.toByte())
            }
            buf.array()
        }
        is GroupMessage.Heartbeat -> ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(TAG_HB)
            .putInt(msg.seq)
            .put(if (msg.muted) 1 else 0)
            .array()
        is GroupMessage.MuteState -> byteArrayOf(TAG_MUTE, if (msg.muted) 1 else 0)
        is GroupMessage.PeerEvent -> {
            require(msg.memberId.size == ID_LEN)
            ByteBuffer.allocate(1 + 1 + ID_LEN).order(ByteOrder.BIG_ENDIAN)
                .put(TAG_PEER_EVENT)
                .put(if (msg.joined) 1 else 0)
                .put(msg.memberId)
                .array()
        }
        GroupMessage.GroupEnd -> byteArrayOf(TAG_GROUP_END)
    }

    fun decode(bytes: ByteArray): GroupMessage? {
        if (bytes.isEmpty()) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return try {
            when (buf.get()) {
                TAG_HOST_CHALLENGE -> {
                    val gLen = buf.get().toInt() and 0xFF
                    if (gLen > 48 || buf.remaining() < gLen + ID_LEN + 1) return null
                    val gBytes = ByteArray(gLen).also { buf.get(it) }
                    val hostId = ByteArray(ID_LEN).also { buf.get(it) }
                    val hLen = buf.get().toInt() and 0xFF
                    if (hLen > 48 || buf.remaining() < hLen + NONCE_LEN + 1) return null
                    val hBytes = ByteArray(hLen).also { buf.get(it) }
                    val nonce = ByteArray(NONCE_LEN).also { buf.get(it) }
                    val sLen = buf.get().toInt() and 0xFF
                    if (sLen != SALT_LEN || buf.remaining() != sLen) return null
                    val salt = ByteArray(sLen).also { buf.get(it) }
                    GroupMessage.HostChallenge(
                        groupName = String(gBytes, Charsets.UTF_8),
                        hostId = hostId,
                        hostName = String(hBytes, Charsets.UTF_8),
                        hostNonce = nonce,
                        salt = salt,
                    )
                }
                TAG_MEMBER_JOIN -> {
                    val isReconnect = buf.get() != 0.toByte()
                    val memberId = ByteArray(ID_LEN).also { buf.get(it) }
                    val nLen = buf.get().toInt() and 0xFF
                    if (nLen > 48 || buf.remaining() != nLen + NONCE_LEN + MAC_LEN) return null
                    val nBytes = ByteArray(nLen).also { buf.get(it) }
                    val nonce = ByteArray(NONCE_LEN).also { buf.get(it) }
                    val mac = ByteArray(MAC_LEN).also { buf.get(it) }
                    GroupMessage.MemberJoin(isReconnect, memberId, String(nBytes, Charsets.UTF_8), nonce, mac)
                }
                TAG_JOIN_ACCEPTED -> {
                    val gLen = buf.get().toInt() and 0xFF
                    if (gLen > 48 || buf.remaining() < gLen + ID_LEN + 1) return null
                    val gBytes = ByteArray(gLen).also { buf.get(it) }
                    val hostId = ByteArray(ID_LEN).also { buf.get(it) }
                    val hLen = buf.get().toInt() and 0xFF
                    if (hLen > 48 || buf.remaining() != hLen + MAC_LEN) return null
                    val hBytes = ByteArray(hLen).also { buf.get(it) }
                    val proof = ByteArray(MAC_LEN).also { buf.get(it) }
                    GroupMessage.JoinAccepted(
                        groupName = String(gBytes, Charsets.UTF_8),
                        hostId = hostId,
                        hostName = String(hBytes, Charsets.UTF_8),
                        hostProof = proof,
                    )
                }
                TAG_REJECT -> {
                    if (buf.remaining() != 1) return null
                    GroupRejectReason.fromCode(buf.get())?.let { GroupMessage.Reject(it) }
                }
                TAG_ROSTER -> {
                    val count = buf.get().toInt() and 0xFF
                    if (count > 32) return null
                    val list = ArrayList<RosterEntry>(count)
                    repeat(count) {
                        val idBytes = ByteArray(ID_LEN).also { buf.get(it) }
                        val nLen = buf.get().toInt() and 0xFF
                        if (nLen > 48 || buf.remaining() < nLen + 1) return null
                        val nBytes = ByteArray(nLen).also { buf.get(it) }
                        val flags = buf.get().toInt() and 0xFF
                        list.add(
                            RosterEntry(
                                memberIdHex = PairingCrypto.bytesToHex(idBytes),
                                displayName = String(nBytes, Charsets.UTF_8),
                                isHost = (flags and 0x01) != 0,
                                isMuted = (flags and 0x02) != 0,
                                isSpeaking = (flags and 0x04) != 0,
                            ),
                        )
                    }
                    if (buf.remaining() != 0) return null
                    GroupMessage.RosterUpdate(list)
                }
                TAG_HB -> {
                    if (buf.remaining() != 5) return null
                    GroupMessage.Heartbeat(buf.int, buf.get() != 0.toByte())
                }
                TAG_MUTE -> {
                    if (buf.remaining() != 1) return null
                    GroupMessage.MuteState(buf.get() != 0.toByte())
                }
                TAG_PEER_EVENT -> {
                    if (buf.remaining() != 1 + ID_LEN) return null
                    val joined = buf.get() != 0.toByte()
                    val memberId = ByteArray(ID_LEN).also { buf.get(it) }
                    GroupMessage.PeerEvent(joined, memberId)
                }
                TAG_GROUP_END -> if (buf.remaining() == 0) GroupMessage.GroupEnd else null
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            p.copyInto(out, destinationOffset = pos)
            pos += p.size
        }
        return out
    }
}
