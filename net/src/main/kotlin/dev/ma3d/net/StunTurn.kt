package dev.ma3d.net

import dev.ma3d.core.Checksums
import dev.ma3d.math.Pcg32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// STUN (RFC 5389) and TURN (RFC 5766) wire codec plus transaction
// management: the NAT-traversal substrate under P2P sessions.
//
// IceLiteSession models candidate gathering abstractly; this layer speaks
// the actual bytes a server-reflexive candidate needs: binding requests
// with XOR-MAPPED-ADDRESS, MESSAGE-INTEGRITY (HMAC-SHA1) and FINGERPRINT
// (CRC-32 xor "STUN"), TURN allocate/refresh/permission/channel-bind with
// long-term credentials, error responses with realm/nonce challenge, and
// RFC 8445 candidate-pair priorities. Retransmission follows the RFC
// schedule (RTO doubling, 7 attempts) driven by an explicit clock so tests
// and rollback-style simulation stay deterministic.
//
// Byte-exactness matters: golden vectors in the tests pin encodings, and
// this codec is a migration surface for the future Rust net core.

/** STUN message classes (bits in the type field). */
public enum class StunClass(
    public val bits: Int,
) {
    REQUEST(0b00),
    INDICATION(0b01),
    SUCCESS_RESPONSE(0b10),
    ERROR_RESPONSE(0b11),
}

/** STUN/TURN methods Ma3d speaks. */
public enum class StunMethod(
    public val code: Int,
) {
    BINDING(0x001),
    ALLOCATE(0x003),
    REFRESH(0x004),
    SEND(0x006),
    DATA(0x007),
    CREATE_PERMISSION(0x008),
    CHANNEL_BIND(0x009),
}

/** An IPv4 or IPv6 socket address as it appears in STUN attributes. */
public data class StunAddress(
    public val ipBytes: ByteArray,
    public val port: Int,
) {
    init {
        require(ipBytes.size == 4 || ipBytes.size == 16) { "address must be IPv4 or IPv6" }
        require(port in 0..65535) { "port out of range" }
    }

    public val isIpv6: Boolean get() = ipBytes.size == 16

    public fun dottedQuad(): String {
        require(!isIpv6) { "not an IPv4 address" }
        return ipBytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
    }

    override fun equals(other: Any?): Boolean = other is StunAddress && port == other.port && ipBytes.contentEquals(other.ipBytes)

    override fun hashCode(): Int = 31 * ipBytes.contentHashCode() + port

    public companion object {
        public fun ipv4(
            a: Int,
            b: Int,
            c: Int,
            d: Int,
            port: Int,
        ): StunAddress {
            require(listOf(a, b, c, d).all { it in 0..255 }) { "octet out of range" }
            return StunAddress(
                byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()),
                port,
            )
        }

        public fun parseIpv4(
            text: String,
            port: Int,
        ): StunAddress {
            val parts = text.split(".")
            require(parts.size == 4) { "invalid IPv4 address: $text" }
            val octets =
                parts.map { part ->
                    part.toIntOrNull()?.takeIf { it in 0..255 }
                        ?: throw IllegalArgumentException("invalid IPv4 octet: $part")
                }
            return ipv4(octets[0], octets[1], octets[2], octets[3], port)
        }
    }
}

/** One STUN attribute (type, raw value); typed accessors live on the codec. */
public class StunAttribute(
    public val type: Int,
    public val value: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is StunAttribute && type == other.type && value.contentEquals(other.value)

    override fun hashCode(): Int = 31 * type + value.contentHashCode()

    override fun toString(): String = "StunAttribute(0x${type.toString(16)}, ${value.size} bytes)"
}

/** Attribute type codes (RFC 5389 / 5766 / 8445). */
public object StunAttr {
    public const val MAPPED_ADDRESS: Int = 0x0001
    public const val USERNAME: Int = 0x0006
    public const val MESSAGE_INTEGRITY: Int = 0x0008
    public const val ERROR_CODE: Int = 0x0009
    public const val CHANNEL_NUMBER: Int = 0x000C
    public const val LIFETIME: Int = 0x000D
    public const val XOR_PEER_ADDRESS: Int = 0x0012
    public const val DATA: Int = 0x0013
    public const val REALM: Int = 0x0014
    public const val NONCE: Int = 0x0015
    public const val XOR_RELAYED_ADDRESS: Int = 0x0016
    public const val REQUESTED_ADDRESS_FAMILY: Int = 0x0017
    public const val XOR_MAPPED_ADDRESS: Int = 0x0020
    public const val PRIORITY: Int = 0x0024
    public const val USE_CANDIDATE: Int = 0x0025
    public const val SOFTWARE: Int = 0x8022
    public const val ALTERNATE_SERVER: Int = 0x8023
    public const val FINGERPRINT: Int = 0x8028
    public const val ICE_CONTROLLED: Int = 0x8029
    public const val ICE_CONTROLLING: Int = 0x802A
}

/** Parsed STUN message. */
public class StunMessage(
    public val method: StunMethod,
    public val messageClass: StunClass,
    public val transactionId: ByteArray,
    public val attributes: List<StunAttribute>,
) {
    init {
        require(transactionId.size == 12) { "transaction id must be 12 bytes" }
    }

    public fun attribute(type: Int): StunAttribute? = attributes.firstOrNull { it.type == type }

    public fun hasAttribute(type: Int): Boolean = attribute(type) != null

    public fun stringAttribute(type: Int): String? = attribute(type)?.value?.decodeToString()

    public fun uint32Attribute(type: Int): Long? {
        val value = attribute(type)?.value ?: return null
        if (value.size < 4) return null
        var result = 0L
        for (i in 0 until 4) result = (result shl 8) or (value[i].toLong() and 0xFF)
        return result
    }

    /** ERROR-CODE attribute decoded as (code, reason), or null. */
    public fun errorCode(): Pair<Int, String>? {
        val value = attribute(StunAttr.ERROR_CODE)?.value ?: return null
        if (value.size < 4) return null
        val code = (value[2].toInt() and 0x07) * 100 + (value[3].toInt() and 0xFF)
        val reason = if (value.size > 4) value.copyOfRange(4, value.size).decodeToString() else ""
        return code to reason
    }
}

/** Thrown when a datagram is not a well-formed STUN message. */
public class StunFormatException(
    message: String,
) : IllegalArgumentException(message)

public object StunCodec {
    public const val MAGIC_COOKIE: Int = 0x2112A442
    public const val HEADER_SIZE: Int = 20
    private const val FINGERPRINT_XOR: Int = 0x5354554E // "STUN"

    /** Type field encoding: method bits interleaved with class bits. */
    public fun encodeType(
        method: StunMethod,
        messageClass: StunClass,
    ): Int {
        val m = method.code
        val c = messageClass.bits
        return (m and 0x000F) or ((c and 0x01) shl 4) or ((m and 0x0070) shl 1) or
            ((c and 0x02) shl 7) or ((m and 0x0F80) shl 2)
    }

    public fun decodeType(type: Int): Pair<StunMethod, StunClass> {
        val methodCode = (type and 0x000F) or ((type ushr 1) and 0x0070) or ((type ushr 2) and 0x0F80)
        val classBits = ((type ushr 4) and 0x01) or ((type ushr 7) and 0x02)
        val method =
            StunMethod.values().firstOrNull { it.code == methodCode }
                ?: throw StunFormatException("unknown STUN method 0x${methodCode.toString(16)}")
        val messageClass = StunClass.values().first { it.bits == classBits }
        return method to messageClass
    }

    public fun isStun(datagram: ByteArray): Boolean {
        if (datagram.size < HEADER_SIZE) return false
        if (datagram[0].toInt() and 0xC0 != 0) return false
        val cookie = readInt(datagram, 4)
        if (cookie != MAGIC_COOKIE) return false
        val length = readShort(datagram, 2)
        return length % 4 == 0 && HEADER_SIZE + length <= datagram.size
    }

    /**
     * Encodes [message]. When [integrityKey] is given, appends
     * MESSAGE-INTEGRITY; when [fingerprint] is true, appends FINGERPRINT
     * last, per RFC ordering rules.
     */
    public fun encode(
        message: StunMessage,
        integrityKey: ByteArray? = null,
        fingerprint: Boolean = true,
    ): ByteArray {
        val attributes =
            message.attributes
                .filter {
                    it.type != StunAttr.MESSAGE_INTEGRITY && it.type != StunAttr.FINGERPRINT
                }.toMutableList()
        // First pass without integrity to compute the length adjustment the
        // HMAC is calculated over (RFC 5389 section 15.4).
        var body = encodeAttributes(attributes)
        if (integrityKey != null) {
            val lengthForHmac = body.size + 24 // integrity attribute itself
            val header = header(message, lengthForHmac)
            val hmac = hmacSha1(integrityKey, header + body)
            attributes.add(StunAttribute(StunAttr.MESSAGE_INTEGRITY, hmac))
            body = encodeAttributes(attributes)
        }
        if (fingerprint) {
            val lengthForCrc = body.size + 8
            val header = header(message, lengthForCrc)
            val crc = Checksums.crc32(header + body) xor FINGERPRINT_XOR
            attributes.add(StunAttribute(StunAttr.FINGERPRINT, intBytes(crc)))
            body = encodeAttributes(attributes)
        }
        return header(message, body.size) + body
    }

    private fun header(
        message: StunMessage,
        bodyLength: Int,
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE)
        writeShort(out, 0, encodeType(message.method, message.messageClass))
        writeShort(out, 2, bodyLength)
        writeInt(out, 4, MAGIC_COOKIE)
        message.transactionId.copyInto(out, 8)
        return out
    }

    private fun encodeAttributes(attributes: List<StunAttribute>): ByteArray {
        val out = mutableListOf<Byte>()
        for (attribute in attributes) {
            val padded = (attribute.value.size + 3) / 4 * 4
            out.add((attribute.type ushr 8).toByte())
            out.add(attribute.type.toByte())
            out.add((attribute.value.size ushr 8).toByte())
            out.add(attribute.value.size.toByte())
            for (byte in attribute.value) out.add(byte)
            repeat(padded - attribute.value.size) { out.add(0) }
        }
        return out.toByteArray()
    }

    /** Parses a datagram; throws [StunFormatException] on malformed input. */
    public fun decode(datagram: ByteArray): StunMessage {
        if (!isStun(datagram)) throw StunFormatException("not a STUN message")
        val type = readShort(datagram, 0)
        val length = readShort(datagram, 2)
        val (method, messageClass) = decodeType(type)
        val transactionId = datagram.copyOfRange(8, 20)
        val attributes = mutableListOf<StunAttribute>()
        var pos = HEADER_SIZE
        val end = HEADER_SIZE + length
        while (pos + 4 <= end) {
            val attrType = readShort(datagram, pos)
            val attrLength = readShort(datagram, pos + 2)
            val valueStart = pos + 4
            if (valueStart + attrLength > end) {
                throw StunFormatException("attribute overruns message")
            }
            attributes.add(
                StunAttribute(attrType, datagram.copyOfRange(valueStart, valueStart + attrLength)),
            )
            pos = valueStart + (attrLength + 3) / 4 * 4
        }
        return StunMessage(method, messageClass, transactionId, attributes)
    }

    /**
     * Verifies MESSAGE-INTEGRITY against [key]. The HMAC covers the header
     * (with length adjusted to include the integrity attribute) and all
     * attributes before it.
     */
    public fun verifyIntegrity(
        datagram: ByteArray,
        key: ByteArray,
    ): Boolean {
        val message =
            try {
                decode(datagram)
            } catch (e: StunFormatException) {
                return false
            }
        val integrity = message.attribute(StunAttr.MESSAGE_INTEGRITY) ?: return false
        // Locate the attribute's offset by walking the encoding.
        var pos = HEADER_SIZE
        var integrityOffset = -1
        for (attribute in message.attributes) {
            if (attribute.type == StunAttr.MESSAGE_INTEGRITY) {
                integrityOffset = pos
                break
            }
            pos += 4 + (attribute.value.size + 3) / 4 * 4
        }
        if (integrityOffset < 0) return false
        val covered = datagram.copyOf(integrityOffset)
        // Length field must point just past the integrity attribute.
        val adjustedLength = integrityOffset - HEADER_SIZE + 24
        writeShort(covered, 2, adjustedLength)
        val expected = hmacSha1(key, covered)
        return constantTimeEquals(expected, integrity.value)
    }

    public fun verifyFingerprint(datagram: ByteArray): Boolean {
        val message =
            try {
                decode(datagram)
            } catch (e: StunFormatException) {
                return false
            }
        val fingerprint = message.attribute(StunAttr.FINGERPRINT) ?: return false
        if (fingerprint.value.size != 4) return false
        var pos = HEADER_SIZE
        var fingerprintOffset = -1
        for (attribute in message.attributes) {
            if (attribute.type == StunAttr.FINGERPRINT) {
                fingerprintOffset = pos
                break
            }
            pos += 4 + (attribute.value.size + 3) / 4 * 4
        }
        if (fingerprintOffset < 0) return false
        val stored = readInt(fingerprint.value, 0)
        val computed = Checksums.crc32(datagram, 0, fingerprintOffset) xor FINGERPRINT_XOR
        return stored == computed
    }

    private fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    public fun hmacSha1(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    /** Long-term credential key: MD5(username ":" realm ":" password). */
    public fun longTermKey(
        username: String,
        realm: String,
        password: String,
    ): ByteArray {
        val digest = java.security.MessageDigest.getInstance("MD5")
        return digest.digest("$username:$realm:$password".encodeToByteArray())
    }

    // -- Attribute builders -------------------------------------------------

    public fun stringAttribute(
        type: Int,
        value: String,
    ): StunAttribute = StunAttribute(type, value.encodeToByteArray())

    public fun uint32Attribute(
        type: Int,
        value: Long,
    ): StunAttribute = StunAttribute(type, intBytes(value.toInt()))

    public fun flagAttribute(type: Int): StunAttribute = StunAttribute(type, ByteArray(0))

    public fun errorCodeAttribute(
        code: Int,
        reason: String,
    ): StunAttribute {
        val reasonBytes = reason.encodeToByteArray()
        val value = ByteArray(4 + reasonBytes.size)
        value[2] = ((code / 100) and 0x07).toByte()
        value[3] = (code % 100).toByte()
        reasonBytes.copyInto(value, 4)
        return StunAttribute(StunAttr.ERROR_CODE, value)
    }

    /**
     * XOR-encoded address attribute (XOR-MAPPED / XOR-PEER / XOR-RELAYED):
     * port xor top 16 bits of cookie; IPv4 xor cookie; IPv6 xor
     * cookie+transactionId.
     */
    public fun xorAddressAttribute(
        type: Int,
        address: StunAddress,
        transactionId: ByteArray,
    ): StunAttribute {
        val family = if (address.isIpv6) 0x02 else 0x01
        val value = ByteArray(4 + address.ipBytes.size)
        value[1] = family.toByte()
        val xPort = address.port xor (MAGIC_COOKIE ushr 16)
        value[2] = (xPort ushr 8).toByte()
        value[3] = xPort.toByte()
        if (address.isIpv6) {
            val mask = ByteArray(16)
            writeInt(mask, 0, MAGIC_COOKIE)
            transactionId.copyInto(mask, 4)
            for (i in 0 until 16) {
                value[4 + i] = (address.ipBytes[i].toInt() xor mask[i].toInt()).toByte()
            }
        } else {
            val cookie = intBytes(MAGIC_COOKIE)
            for (i in 0 until 4) {
                value[4 + i] = (address.ipBytes[i].toInt() xor cookie[i].toInt()).toByte()
            }
        }
        return StunAttribute(type, value)
    }

    public fun decodeXorAddress(
        attribute: StunAttribute,
        transactionId: ByteArray,
    ): StunAddress {
        val value = attribute.value
        require(value.size >= 4) { "address attribute too short" }
        val family = value[1].toInt() and 0xFF
        val xPort = ((value[2].toInt() and 0xFF) shl 8) or (value[3].toInt() and 0xFF)
        val port = xPort xor (MAGIC_COOKIE ushr 16)
        return when (family) {
            0x01 -> {
                require(value.size >= 8) { "IPv4 address attribute too short" }
                val cookie = intBytes(MAGIC_COOKIE)
                val ip = ByteArray(4) { i -> (value[4 + i].toInt() xor cookie[i].toInt()).toByte() }
                StunAddress(ip, port)
            }
            0x02 -> {
                require(value.size >= 20) { "IPv6 address attribute too short" }
                val mask = ByteArray(16)
                writeInt(mask, 0, MAGIC_COOKIE)
                transactionId.copyInto(mask, 4)
                val ip = ByteArray(16) { i -> (value[4 + i].toInt() xor mask[i].toInt()).toByte() }
                StunAddress(ip, port)
            }
            else -> throw StunFormatException("unknown address family $family")
        }
    }

    public fun channelNumberAttribute(channel: Int): StunAttribute {
        require(channel in 0x4000..0x7FFF) { "channel number out of range" }
        val value = ByteArray(4)
        writeShort(value, 0, channel)
        return StunAttribute(StunAttr.CHANNEL_NUMBER, value)
    }

    // -- Byte helpers -------------------------------------------------------

    public fun intBytes(value: Int): ByteArray {
        val out = ByteArray(4)
        writeInt(out, 0, value)
        return out
    }

    private fun readShort(
        data: ByteArray,
        offset: Int,
    ): Int = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readInt(
        data: ByteArray,
        offset: Int,
    ): Int {
        var value = 0
        for (i in 0 until 4) value = (value shl 8) or (data[offset + i].toInt() and 0xFF)
        return value
    }

    private fun writeShort(
        data: ByteArray,
        offset: Int,
        value: Int,
    ) {
        data[offset] = (value ushr 8).toByte()
        data[offset + 1] = value.toByte()
    }

    private fun writeInt(
        data: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) data[offset + i] = (value ushr (24 - 8 * i)).toByte()
    }
}

/** Deterministic transaction-id source (seeded; ids are not secrets). */
public class TransactionIds(
    seed: Long,
) {
    private val random = Pcg32(seed)

    public fun next(): ByteArray {
        val id = ByteArray(12)
        for (i in id.indices) id[i] = random.nextInt(256).toByte()
        return id
    }
}

/**
 * One outstanding STUN transaction with the RFC retransmission schedule:
 * send, wait RTO, double, up to [maxAttempts] sends, then fail. Driven by
 * an explicit millisecond clock.
 */
public class StunTransaction(
    public val request: ByteArray,
    public val transactionId: ByteArray,
    public val initialRtoMs: Long = 500L,
    public val maxAttempts: Int = 7,
) {
    init {
        require(initialRtoMs > 0 && maxAttempts >= 1) { "invalid retransmission parameters" }
    }

    public var attempts: Int = 0
        private set
    public var nextSendAtMs: Long = Long.MIN_VALUE
        private set
    public var completed: Boolean = false
        private set
    public var failed: Boolean = false
        private set

    private var currentRtoMs: Long = initialRtoMs

    /** True when the caller should (re)send [request] at [nowMs]. */
    public fun pollSend(nowMs: Long): Boolean {
        if (completed || failed) return false
        if (nowMs < nextSendAtMs) return false
        if (attempts >= maxAttempts) {
            failed = true
            return false
        }
        attempts++
        nextSendAtMs = nowMs + currentRtoMs
        currentRtoMs *= 2
        return true
    }

    /** Matches a response datagram to this transaction. */
    public fun acceptResponse(datagram: ByteArray): StunMessage? {
        if (completed) return null
        val message =
            try {
                StunCodec.decode(datagram)
            } catch (e: StunFormatException) {
                return null
            }
        if (!message.transactionId.contentEquals(transactionId)) return null
        if (message.messageClass == StunClass.REQUEST ||
            message.messageClass == StunClass.INDICATION
        ) {
            return null
        }
        completed = true
        return message
    }
}

/** RFC 8445 candidate priorities and pair ordering. */
public object IcePriority {
    public const val TYPE_PREFERENCE_HOST: Int = 126
    public const val TYPE_PREFERENCE_SRFLX: Int = 100
    public const val TYPE_PREFERENCE_PRFLX: Int = 110
    public const val TYPE_PREFERENCE_RELAY: Int = 0

    /** priority = 2^24*typePref + 2^8*localPref + (256 - componentId) */
    public fun candidatePriority(
        typePreference: Int,
        localPreference: Int,
        componentId: Int,
    ): Long {
        require(typePreference in 0..126) { "type preference out of range" }
        require(localPreference in 0..65535) { "local preference out of range" }
        require(componentId in 1..256) { "component id out of range" }
        return (typePreference.toLong() shl 24) +
            (localPreference.toLong() shl 8) +
            (256 - componentId)
    }

    /**
     * Pair priority: 2^32*min(G,D) + 2*max(G,D) + (G>D ? 1 : 0), where G is
     * the controlling agent's candidate priority. Returned as unsigned
     * comparison key in a Long (values fit: min < 2^31).
     */
    public fun pairPriority(
        controlling: Long,
        controlled: Long,
    ): Long {
        val min = minOf(controlling, controlled)
        val max = maxOf(controlling, controlled)
        return (min shl 32) + 2 * max + if (controlling > controlled) 1 else 0
    }
}

/**
 * TURN client session state machine (allocate -> refresh -> permissions /
 * channels), transport-agnostic: it builds request bytes and consumes
 * responses, the caller owns the socket. Handles the 401 challenge flow
 * (realm/nonce) transparently after the first response.
 */
public class TurnClient(
    public val username: String,
    private val password: String,
    seed: Long,
    public val software: String = "ma3d",
) {
    private val ids = TransactionIds(seed)

    public var realm: String? = null
        private set
    public var nonce: String? = null
        private set
    public var relayedAddress: StunAddress? = null
        private set
    public var mappedAddress: StunAddress? = null
        private set
    public var lifetimeSeconds: Long = 0L
        private set
    public var allocated: Boolean = false
        private set

    private val channels: MutableMap<Int, StunAddress> = mutableMapOf()
    private var nextChannel: Int = 0x4000

    private fun credentials(attributes: MutableList<StunAttribute>) {
        attributes.add(StunCodec.stringAttribute(StunAttr.USERNAME, username))
        realm?.let { attributes.add(StunCodec.stringAttribute(StunAttr.REALM, it)) }
        nonce?.let { attributes.add(StunCodec.stringAttribute(StunAttr.NONCE, it)) }
        attributes.add(StunCodec.stringAttribute(StunAttr.SOFTWARE, software))
    }

    private fun integrityKey(): ByteArray? {
        val currentRealm = realm ?: return null
        return StunCodec.longTermKey(username, currentRealm, password)
    }

    private fun buildRequest(
        method: StunMethod,
        extra: List<StunAttribute>,
    ): StunTransaction {
        val transactionId = ids.next()
        val attributes = mutableListOf<StunAttribute>()
        attributes.addAll(extra)
        credentials(attributes)
        val message = StunMessage(method, StunClass.REQUEST, transactionId, attributes)
        val bytes = StunCodec.encode(message, integrityKey = integrityKey())
        return StunTransaction(bytes, transactionId)
    }

    /** Allocate request; first call is unauthenticated, expect 401. */
    public fun allocateRequest(lifetimeSeconds: Long = 600L): StunTransaction =
        buildRequest(
            StunMethod.ALLOCATE,
            listOf(
                StunAttribute(StunAttr.REQUESTED_ADDRESS_FAMILY, byteArrayOf(0x01, 0, 0, 0)),
                StunCodec.uint32Attribute(StunAttr.LIFETIME, lifetimeSeconds),
            ),
        )

    public fun refreshRequest(lifetimeSeconds: Long = 600L): StunTransaction =
        buildRequest(
            StunMethod.REFRESH,
            listOf(StunCodec.uint32Attribute(StunAttr.LIFETIME, lifetimeSeconds)),
        )

    /** Deallocation is a refresh with lifetime 0. */
    public fun deallocateRequest(): StunTransaction = refreshRequest(0L)

    public fun createPermissionRequest(peer: StunAddress): StunTransaction {
        val transactionId = ids.next()
        val attributes =
            mutableListOf(
                StunCodec.xorAddressAttribute(StunAttr.XOR_PEER_ADDRESS, peer, transactionId),
            )
        credentials(attributes)
        val message = StunMessage(StunMethod.CREATE_PERMISSION, StunClass.REQUEST, transactionId, attributes)
        return StunTransaction(
            StunCodec.encode(message, integrityKey = integrityKey()),
            transactionId,
        )
    }

    /** Binds the next free channel to [peer]; returns (channel, transaction). */
    public fun channelBindRequest(peer: StunAddress): Pair<Int, StunTransaction> {
        val channel = nextChannel++
        require(channel <= 0x7FFF) { "channel numbers exhausted" }
        channels[channel] = peer
        val transactionId = ids.next()
        val attributes =
            mutableListOf(
                StunCodec.channelNumberAttribute(channel),
                StunCodec.xorAddressAttribute(StunAttr.XOR_PEER_ADDRESS, peer, transactionId),
            )
        credentials(attributes)
        val message = StunMessage(StunMethod.CHANNEL_BIND, StunClass.REQUEST, transactionId, attributes)
        return channel to
            StunTransaction(
                StunCodec.encode(message, integrityKey = integrityKey()),
                transactionId,
            )
    }

    public fun channelPeer(channel: Int): StunAddress? = channels[channel]

    /** ChannelData framing: 4-byte header + payload (not a STUN message). */
    public fun encodeChannelData(
        channel: Int,
        payload: ByteArray,
    ): ByteArray {
        require(channel in 0x4000..0x7FFF) { "channel out of range" }
        val out = ByteArray(4 + payload.size)
        out[0] = (channel ushr 8).toByte()
        out[1] = channel.toByte()
        out[2] = (payload.size ushr 8).toByte()
        out[3] = payload.size.toByte()
        payload.copyInto(out, 4)
        return out
    }

    public fun decodeChannelData(datagram: ByteArray): Pair<Int, ByteArray>? {
        if (datagram.size < 4) return null
        val channel = ((datagram[0].toInt() and 0xFF) shl 8) or (datagram[1].toInt() and 0xFF)
        if (channel !in 0x4000..0x7FFF) return null
        val length = ((datagram[2].toInt() and 0xFF) shl 8) or (datagram[3].toInt() and 0xFF)
        if (4 + length > datagram.size) return null
        return channel to datagram.copyOfRange(4, 4 + length)
    }

    /**
     * Consumes a response. Returns true when it changed session state
     * (challenge stored, allocation granted/refreshed). 438 (stale nonce)
     * updates the nonce so the caller can retry.
     */
    public fun handleResponse(message: StunMessage): Boolean {
        when (message.messageClass) {
            StunClass.ERROR_RESPONSE -> {
                val (code, _) = message.errorCode() ?: return false
                if (code == 401 || code == 438) {
                    realm = message.stringAttribute(StunAttr.REALM) ?: realm
                    nonce = message.stringAttribute(StunAttr.NONCE) ?: nonce
                    return true
                }
                if (code == 486 || code == 437) {
                    allocated = false
                    return true
                }
                return false
            }
            StunClass.SUCCESS_RESPONSE -> {
                when (message.method) {
                    StunMethod.ALLOCATE -> {
                        message.attribute(StunAttr.XOR_RELAYED_ADDRESS)?.let {
                            relayedAddress = StunCodec.decodeXorAddress(it, message.transactionId)
                        }
                        message.attribute(StunAttr.XOR_MAPPED_ADDRESS)?.let {
                            mappedAddress = StunCodec.decodeXorAddress(it, message.transactionId)
                        }
                        lifetimeSeconds = message.uint32Attribute(StunAttr.LIFETIME) ?: 0L
                        allocated = relayedAddress != null
                        return true
                    }
                    StunMethod.REFRESH -> {
                        lifetimeSeconds = message.uint32Attribute(StunAttr.LIFETIME) ?: 0L
                        allocated = lifetimeSeconds > 0
                        return true
                    }
                    else -> return true
                }
            }
            else -> return false
        }
    }
}
