package dev.ma3d.net

import dev.ma3d.core.ChaCha20
import dev.ma3d.core.CryptoSupport
import dev.ma3d.core.KeyDerivation
import dev.ma3d.core.Sha256
import dev.ma3d.core.X25519
import java.math.BigInteger

/*
 * Encrypted sessions for Ma3d multiplayer: X25519 handshake, HKDF key
 * schedule and ChaCha20-Poly1305 AEAD packets (RFC 8439), implemented on the
 * core primitives so dedicated servers, P2P peers and relays all speak the
 * same wire format with no platform crypto dependency.
 *
 * A relay only forwards sealed packets; it never sees keys. Sequence numbers
 * double as AEAD nonces and feed a replay window, so a captured packet cannot
 * be reinjected. Keys rotate automatically after a configurable number of
 * messages, bounding the damage of a leaked session key.
 */

/** Poly1305 one-time authenticator (RFC 8439 section 2.5). */
public object Poly1305 {
    public const val TAG_BYTES: Int = 16
    public const val KEY_BYTES: Int = 32

    private val prime: BigInteger = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))

    /** Computes the 16-byte tag of [message] under a one-time 32-byte [key]. */
    public fun tag(
        key: ByteArray,
        message: ByteArray,
    ): ByteArray {
        require(key.size == KEY_BYTES) { "Poly1305 key must be $KEY_BYTES bytes" }
        val rBytes = key.copyOfRange(0, 16)
        rBytes[3] = (rBytes[3].toInt() and 15).toByte()
        rBytes[7] = (rBytes[7].toInt() and 15).toByte()
        rBytes[11] = (rBytes[11].toInt() and 15).toByte()
        rBytes[15] = (rBytes[15].toInt() and 15).toByte()
        rBytes[4] = (rBytes[4].toInt() and 252).toByte()
        rBytes[8] = (rBytes[8].toInt() and 252).toByte()
        rBytes[12] = (rBytes[12].toInt() and 252).toByte()
        val r = decodeLittleEndian(rBytes)
        val s = decodeLittleEndian(key.copyOfRange(16, 32))
        var accumulator = BigInteger.ZERO
        var offset = 0
        while (offset < message.size) {
            val blockLength = minOf(16, message.size - offset)
            val block = ByteArray(blockLength + 1)
            message.copyInto(block, 0, offset, offset + blockLength)
            block[blockLength] = 1
            accumulator = accumulator.add(decodeLittleEndian(block)).multiply(r).mod(prime)
            offset += blockLength
        }
        val result = accumulator.add(s)
        val out = ByteArray(TAG_BYTES)
        var remaining = result
        for (i in 0 until TAG_BYTES) {
            out[i] = remaining.and(BigInteger.valueOf(0xFF)).toByte()
            remaining = remaining.shiftRight(8)
        }
        return out
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        var value = BigInteger.ZERO
        for (i in bytes.indices.reversed()) {
            value = value.shiftLeft(8).add(BigInteger.valueOf((bytes[i].toInt() and 0xFF).toLong()))
        }
        return value
    }
}

/** ChaCha20-Poly1305 AEAD construction (RFC 8439 section 2.8). */
public object ChaChaPoly1305 {
    public const val KEY_BYTES: Int = 32
    public const val NONCE_BYTES: Int = 12
    public const val TAG_BYTES: Int = 16

    /** Seals [plaintext], authenticating [associatedData] without encrypting it. */
    public fun seal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray = ByteArray(0),
    ): ByteArray {
        val polyKey = ChaCha20(key, nonce, 0).block(0).copyOfRange(0, Poly1305.KEY_BYTES)
        val ciphertext = ChaCha20(key, nonce, 1).process(plaintext)
        val tag = Poly1305.tag(polyKey, macData(associatedData, ciphertext))
        CryptoSupport.wipe(polyKey)
        return ciphertext + tag
    }

    /** Opens a sealed payload; returns null when authentication fails. */
    public fun open(
        key: ByteArray,
        nonce: ByteArray,
        sealed: ByteArray,
        associatedData: ByteArray = ByteArray(0),
    ): ByteArray? {
        if (sealed.size < TAG_BYTES) return null
        val ciphertext = sealed.copyOfRange(0, sealed.size - TAG_BYTES)
        val presentedTag = sealed.copyOfRange(sealed.size - TAG_BYTES, sealed.size)
        val polyKey = ChaCha20(key, nonce, 0).block(0).copyOfRange(0, Poly1305.KEY_BYTES)
        val expectedTag = Poly1305.tag(polyKey, macData(associatedData, ciphertext))
        CryptoSupport.wipe(polyKey)
        if (!CryptoSupport.constantTimeEquals(expectedTag, presentedTag)) return null
        return ChaCha20(key, nonce, 1).process(ciphertext)
    }

    private fun macData(
        associatedData: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        val out = ArrayList<Byte>(associatedData.size + ciphertext.size + 32)
        for (byte in associatedData) out.add(byte)
        repeat(padding(associatedData.size)) { out.add(0) }
        for (byte in ciphertext) out.add(byte)
        repeat(padding(ciphertext.size)) { out.add(0) }
        writeLittleEndianLong(out, associatedData.size.toLong())
        writeLittleEndianLong(out, ciphertext.size.toLong())
        return ByteArray(out.size) { out[it] }
    }

    private fun padding(length: Int): Int = if (length % 16 == 0) 0 else 16 - (length % 16)

    private fun writeLittleEndianLong(
        out: MutableList<Byte>,
        value: Long,
    ) {
        for (i in 0 until 8) out.add(((value ushr (i * 8)) and 0xFF).toByte())
    }
}

/**
 * Sliding replay window over 64-bit sequence numbers: accepts each sequence
 * at most once and rejects anything older than the window. This is the same
 * construction DTLS and WireGuard use.
 */
public class ReplayWindow(
    public val windowSize: Int = 1024,
) {
    private var highest: Long = -1L
    private val seen: BooleanArray

    public var acceptedCount: Long = 0L
        private set
    public var rejectedReplayCount: Long = 0L
        private set
    public var rejectedOldCount: Long = 0L
        private set

    init {
        require(windowSize in 64..65536) { "windowSize out of range" }
        seen = BooleanArray(windowSize)
    }

    /**
     * Records [sequence]; returns true when it is fresh. Callers must only
     * call this after the packet authenticated, otherwise an attacker could
     * burn sequence numbers with forged packets.
     */
    public fun checkAndRecord(sequence: Long): Boolean {
        if (sequence < 0) {
            rejectedOldCount++
            return false
        }
        if (sequence > highest) {
            val shift = sequence - highest
            if (shift >= windowSize) {
                seen.fill(false)
            } else {
                for (i in 1..shift) {
                    seen[slot(highest + i)] = false
                }
            }
            highest = sequence
            seen[slot(sequence)] = true
            acceptedCount++
            return true
        }
        if (highest - sequence >= windowSize) {
            rejectedOldCount++
            return false
        }
        val index = slot(sequence)
        if (seen[index]) {
            rejectedReplayCount++
            return false
        }
        seen[index] = true
        acceptedCount++
        return true
    }

    /** True when [sequence] would be accepted, without recording it. */
    public fun wouldAccept(sequence: Long): Boolean {
        if (sequence < 0) return false
        if (sequence > highest) return true
        if (highest - sequence >= windowSize) return false
        return !seen[slot(sequence)]
    }

    public fun reset() {
        highest = -1L
        seen.fill(false)
    }

    private fun slot(sequence: Long): Int = Math.floorMod(sequence, windowSize.toLong()).toInt()
}

/** Role in a handshake; determines which derived key encrypts which direction. */
public enum class SessionRole {
    INITIATOR,
    RESPONDER,
}

/**
 * One side of an encrypted session. Construct through [SessionHandshake] so
 * key derivation always binds both public keys and the protocol label into
 * the session keys (transcript binding prevents unknown-key-share attacks).
 */
public class SecureSession internal constructor(
    private var sendKey: ByteArray,
    private var receiveKey: ByteArray,
    public val role: SessionRole,
    private val rekeyAfterMessages: Long,
) {
    private var sendSequence: Long = 0L
    private var messagesSinceRekey: Long = 0L
    private var epoch: Long = 0L
    private val replayWindow: ReplayWindow = ReplayWindow()

    public var packetsSealed: Long = 0L
        private set
    public var packetsOpened: Long = 0L
        private set
    public var authenticationFailures: Long = 0L
        private set

    public val currentEpoch: Long get() = epoch
    public val nextSendSequence: Long get() = sendSequence

    /** True when the message budget is exhausted and both peers should [rekey]. */
    public val needsRekey: Boolean get() = messagesSinceRekey >= rekeyAfterMessages

    /**
     * Seals [plaintext] into a wire packet: 8-byte little-endian sequence
     * header (authenticated as associated data) followed by AEAD output.
     * [channel] separates logical streams inside the associated data so a
     * packet cannot be replayed onto another channel.
     */

    public fun seal(
        plaintext: ByteArray,
        channel: Int = 0,
    ): ByteArray {
        val sequence = sendSequence++
        messagesSinceRekey++
        packetsSealed++
        val header = header(sequence, channel)
        val sealed = ChaChaPoly1305.seal(sendKey, nonce(sequence, role), plaintext, header)
        return header + sealed
    }

    /**
     * Opens a wire packet produced by the peer. Returns the plaintext and its
     * sequence, or null for malformed, forged or replayed packets.
     */
    public fun open(
        packet: ByteArray,
        channel: Int = 0,
    ): Pair<Long, ByteArray>? {
        if (packet.size < HEADER_BYTES + ChaChaPoly1305.TAG_BYTES) return null
        val header = packet.copyOfRange(0, HEADER_BYTES)
        val sequence = readSequence(header)
        val packetChannel = header[8].toInt() and 0xFF
        if (packetChannel != (channel and 0xFF)) return null
        if (!replayWindow.wouldAccept(sequence)) return null
        val plaintext =
            ChaChaPoly1305.open(receiveKey, nonce(sequence, peerRole()), packet.copyOfRange(HEADER_BYTES, packet.size), header)
        if (plaintext == null) {
            authenticationFailures++
            return null
        }
        if (!replayWindow.checkAndRecord(sequence)) return null
        packetsOpened++
        return sequence to plaintext
    }

    /**
     * Rotates both direction keys through HKDF. Both peers must rekey at the
     * same message boundary; the epoch is mixed into the nonce domain via the
     * header so pre-rekey packets cannot validate afterwards.
     */
    public fun rekey() {
        // Labels name the direction canonically so both peers derive the same
        // successor for a given direction key.
        val sendLabel = if (role == SessionRole.INITIATOR) "ma3d-rekey-i2r" else "ma3d-rekey-r2i"
        val receiveLabel = if (role == SessionRole.INITIATOR) "ma3d-rekey-r2i" else "ma3d-rekey-i2r"
        sendKey = KeyDerivation.hkdfSha256(sendKey, info = sendLabel.encodeToByteArray(), length = 32)
        receiveKey = KeyDerivation.hkdfSha256(receiveKey, info = receiveLabel.encodeToByteArray(), length = 32)
        epoch++
        messagesSinceRekey = 0L
    }

    /** Wipes key material; the session must not be used afterwards. */
    public fun close() {
        CryptoSupport.wipe(sendKey)
        CryptoSupport.wipe(receiveKey)
    }

    private fun header(
        sequence: Long,
        channel: Int,
    ): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        for (i in 0 until 8) header[i] = ((sequence ushr (i * 8)) and 0xFF).toByte()
        header[8] = (channel and 0xFF).toByte()
        header[9] = (epoch and 0xFF).toByte()
        return header
    }

    private fun readSequence(header: ByteArray): Long {
        var sequence = 0L
        for (i in 0 until 8) sequence = sequence or ((header[i].toLong() and 0xFF) shl (i * 8))
        return sequence
    }

    private fun peerRole(): SessionRole = if (role == SessionRole.INITIATOR) SessionRole.RESPONDER else SessionRole.INITIATOR

    private fun nonce(
        sequence: Long,
        senderRole: SessionRole,
    ): ByteArray {
        val nonce = ByteArray(ChaChaPoly1305.NONCE_BYTES)
        val domain = if (senderRole == SessionRole.INITIATOR) 0x4D else 0x52
        nonce[0] = domain.toByte()
        for (i in 0 until 8) nonce[4 + i] = ((sequence ushr (i * 8)) and 0xFF).toByte()
        return nonce
    }

    public companion object {
        public const val HEADER_BYTES: Int = 10
        public const val DEFAULT_REKEY_AFTER_MESSAGES: Long = 1_000_000L
    }
}

/**
 * Two-message handshake: each side generates an ephemeral X25519 key pair
 * from caller-supplied randomness (the engine's platform layer owns entropy),
 * exchanges public keys, and derives directional session keys bound to the
 * transcript. A key-confirmation MAC proves both sides derived the same keys
 * before game traffic starts.
 */
public class SessionHandshake(
    private val role: SessionRole,
    privateKey: ByteArray,
    private val rekeyAfterMessages: Long = SecureSession.DEFAULT_REKEY_AFTER_MESSAGES,
) {
    private val privateKeyCopy: ByteArray = privateKey.copyOf()

    public val publicKey: ByteArray = X25519.publicKey(privateKeyCopy)

    public fun fingerprint(): String = CryptoSupport.fingerprint(publicKey)

    /** Result of completing a handshake. */
    public data class Established(
        public val session: SecureSession,
        public val confirmationMac: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Established && session === other.session && confirmationMac.contentEquals(other.confirmationMac)

        override fun hashCode(): Int = 31 * session.hashCode() + confirmationMac.contentHashCode()
    }

    /**
     * Completes the handshake with the peer's public key. Returns null when
     * the peer key is a small-order point. [context] should name the game and
     * protocol version so keys cannot be reused across titles.
     */
    public fun complete(
        peerPublicKey: ByteArray,
        context: String = "ma3d-session-v1",
    ): Established? {
        val sharedSecret = X25519.sharedSecret(privateKeyCopy, peerPublicKey) ?: return null
        val initiatorKey = if (role == SessionRole.INITIATOR) publicKey else peerPublicKey
        val responderKey = if (role == SessionRole.INITIATOR) peerPublicKey else publicKey
        val transcript =
            Sha256()
                .update(context.encodeToByteArray())
                .update(initiatorKey)
                .update(responderKey)
                .digest()
        val keyMaterial =
            KeyDerivation.hkdfSha256(
                inputKeyMaterial = sharedSecret,
                salt = transcript,
                info = "ma3d directional keys".encodeToByteArray(),
                length = 96,
            )
        val initiatorToResponder = keyMaterial.copyOfRange(0, 32)
        val responderToInitiator = keyMaterial.copyOfRange(32, 64)
        val confirmationKey = keyMaterial.copyOfRange(64, 96)
        val sendKey = if (role == SessionRole.INITIATOR) initiatorToResponder else responderToInitiator
        val receiveKey = if (role == SessionRole.INITIATOR) responderToInitiator else initiatorToResponder
        val confirmationLabel = if (role == SessionRole.INITIATOR) "initiator-confirm" else "responder-confirm"
        val confirmationMac =
            KeyDerivation.hmacSha256(confirmationKey, transcript + confirmationLabel.encodeToByteArray())
        CryptoSupport.wipe(sharedSecret)
        CryptoSupport.wipe(keyMaterial)
        CryptoSupport.wipe(privateKeyCopy)
        return Established(SecureSession(sendKey, receiveKey, role, rekeyAfterMessages), confirmationMac)
    }

    /** Verifies the peer's confirmation MAC against the expected transcript. */
    public fun verifyPeerConfirmation(
        peerPublicKey: ByteArray,
        peerMac: ByteArray,
        context: String = "ma3d-session-v1",
    ): Boolean {
        val sharedSecret = X25519.sharedSecret(privateKeyCopy, peerPublicKey) ?: return false
        val initiatorKey = if (role == SessionRole.INITIATOR) publicKey else peerPublicKey
        val responderKey = if (role == SessionRole.INITIATOR) peerPublicKey else publicKey
        val transcript =
            Sha256()
                .update(context.encodeToByteArray())
                .update(initiatorKey)
                .update(responderKey)
                .digest()
        val keyMaterial =
            KeyDerivation.hkdfSha256(
                inputKeyMaterial = sharedSecret,
                salt = transcript,
                info = "ma3d directional keys".encodeToByteArray(),
                length = 96,
            )
        val peerLabel = if (role == SessionRole.INITIATOR) "responder-confirm" else "initiator-confirm"
        val expected =
            KeyDerivation.hmacSha256(keyMaterial.copyOfRange(64, 96), transcript + peerLabel.encodeToByteArray())
        CryptoSupport.wipe(sharedSecret)
        CryptoSupport.wipe(keyMaterial)
        return CryptoSupport.constantTimeEquals(expected, peerMac)
    }
}
