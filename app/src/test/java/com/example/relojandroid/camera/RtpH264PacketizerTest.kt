package com.example.relojandroid.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class RtpH264PacketizerTest {
    private val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1f, 0x01)
    private val pps = byteArrayOf(0x68, 0x01)

    private fun seq(p: ByteArray) = ByteBuffer.wrap(p).getShort(2).toInt() and 0xFFFF
    private fun ts(p: ByteArray) = ByteBuffer.wrap(p).getInt(4).toLong() and 0xFFFFFFFFL
    private fun marker(p: ByteArray) = p[1].toInt() and 0x80 != 0
    private fun payload(p: ByteArray) = p.copyOfRange(12, p.size)

    @Test
    fun smallNalIsSentAsSinglePacketWithMarker() {
        val nal = byteArrayOf(0x41, 1, 2, 3)
        val packets = RtpH264Packetizer(ssrc = 7).packetize(listOf(nal), 1_000_000, keyframe = false)
        assertEquals(1, packets.size)
        assertEquals(0x80, packets[0][0].toInt() and 0xFF)
        assertEquals(96, packets[0][1].toInt() and 0x7F)
        assertTrue(marker(packets[0]))
        assertEquals(90_000L, ts(packets[0]))
        assertEquals(7, ByteBuffer.wrap(packets[0]).getInt(8))
        assertArrayEquals(nal, payload(packets[0]))
    }

    @Test
    fun keyframePrependsParameterSetsWhenMissing() {
        val idr = byteArrayOf(0x65, 9, 9)
        val packets = RtpH264Packetizer(ssrc = 1).packetize(listOf(idr), 0, keyframe = true, sps = sps, pps = pps)
        assertEquals(3, packets.size)
        assertArrayEquals(sps, payload(packets[0]))
        assertArrayEquals(pps, payload(packets[1]))
        assertArrayEquals(idr, payload(packets[2]))
        assertFalse(marker(packets[0]))
        assertFalse(marker(packets[1]))
        assertTrue(marker(packets[2]))
        assertEquals(listOf(0, 1, 2), packets.map { seq(it) })
    }

    @Test
    fun parameterSetsAreNotDuplicatedWhenAlreadyInTheUnit() {
        val idr = byteArrayOf(0x65, 9)
        val packets = RtpH264Packetizer(ssrc = 1).packetize(listOf(sps, pps, idr), 0, keyframe = true, sps = sps, pps = pps)
        assertEquals(3, packets.size)
    }

    @Test
    fun largeNalIsFragmentedWithFuA() {
        val nal = ByteArray(3001) { (it % 251).toByte() }.also { it[0] = 0x65 }
        val packets = RtpH264Packetizer(ssrc = 1, maxPayload = 1000).packetize(listOf(nal), 0, keyframe = false)
        assertEquals(4, packets.size)
        val first = payload(packets.first())
        val last = payload(packets.last())
        assertEquals((0x65 and 0xE0) or 28, first[0].toInt() and 0xFF)
        assertEquals(0x80 or 5, first[1].toInt() and 0xFF)
        assertEquals(5, last[1].toInt() and 0x1F)
        assertTrue(last[1].toInt() and 0x40 != 0)
        assertTrue(packets.dropLast(1).none { marker(it) })
        assertTrue(marker(packets.last()))
        // Reassembly gives back the NAL without its header byte.
        val rebuilt = packets.flatMap { payload(it).drop(2) }.toByteArray()
        assertArrayEquals(nal.copyOfRange(1, nal.size), rebuilt)
    }

    @Test
    fun sequenceWrapsAndTimestampUsesNinetyKilohertz() {
        val packetizer = RtpH264Packetizer(ssrc = 1, startSequence = 0xFFFF)
        val a = packetizer.packetize(listOf(byteArrayOf(0x41, 1)), 0, false).single()
        val b = packetizer.packetize(listOf(byteArrayOf(0x41, 1)), 33_333, false).single()
        assertEquals(0xFFFF, seq(a))
        assertEquals(0, seq(b))
        assertEquals(2999L, ts(b))
    }
}
