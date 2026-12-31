package dev.ma3d.kmp

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.nio.ByteOrder as NioByteOrder

public class JvmInteropTest {
    @Test
    public fun platformActualsReportJvm() {
        assertTrue(platformName().startsWith("JVM"))
        assertEquals(NioByteOrder.nativeOrder() == NioByteOrder.LITTLE_ENDIAN, platformIsLittleEndian())
    }

    @Test
    public fun byteBufferBridgeRoundTrips() {
        val writer = ByteWriter()
        writer.writeInt(0x01020304)
        writer.writeString("ma3d")
        val buffer = writer.toByteBuffer()
        assertEquals(NioByteOrder.LITTLE_ENDIAN, buffer.order())
        val reader = buffer.toByteReader()
        assertEquals(0x01020304, reader.readInt())
        assertEquals("ma3d", reader.readString())
        reader.requireExhausted()
    }

    @Test
    public fun byteBufferReaderHonorsBigEndian() {
        val buffer = ByteBuffer.allocate(4).order(NioByteOrder.BIG_ENDIAN)
        buffer.putInt(0x01020304)
        buffer.flip()
        assertEquals(0x01020304, buffer.toByteReader().readInt())
    }

    @Test
    public fun framePacerArmsThenTicks() {
        val pacer = JvmFramePacer(ticksPerSecond = 60)
        assertEquals(0, pacer.beginFrame())
        val ticks = pacer.beginFrame()
        assertTrue(ticks in 0..5)
        assertTrue(pacer.alpha() in 0.0..1.0)
        pacer.reset()
        assertEquals(0L, pacer.totalTicks)
        assertEquals(0, pacer.beginFrame())
    }

    @Test
    public fun processorsAtLeastOne() {
        assertTrue(availableProcessors() >= 1)
    }
}
