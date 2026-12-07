package com.example.relojandroid.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class Fmp4Test {
    private val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0x11, 0x22)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

    private fun topLevelBoxes(data: ByteArray): List<Pair<String, Int>> {
        val buf = ByteBuffer.wrap(data)
        val boxes = ArrayList<Pair<String, Int>>()
        while (buf.remaining() >= 8) {
            val size = buf.int
            val type = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
            boxes += type to size
            buf.position(buf.position() + size - 8)
        }
        return boxes
    }

    @Test
    fun codecStringUsesProfileCompatibilityAndLevel() {
        assertEquals("avc1.42C01F", Fmp4.codecString(sps))
    }

    @Test
    fun splitNalUnitsHandlesThreeAndFourByteStartCodes() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3)
        val nals = Fmp4.splitNalUnits(data)
        assertEquals(2, nals.size)
        assertArrayEquals(byteArrayOf(0x67, 1, 2), nals[0])
        assertArrayEquals(byteArrayOf(0x68, 3), nals[1])
        assertEquals(7, Fmp4.nalType(nals[0]))
    }

    @Test
    fun annexBToAvccPrefixesEachNalWithItsLength() {
        val avcc = Fmp4.annexBToAvcc(byteArrayOf(0, 0, 0, 1, 0x65, 9, 9, 9))
        assertArrayEquals(byteArrayOf(0, 0, 0, 4, 0x65, 9, 9, 9), avcc)
    }

    @Test
    fun initSegmentHasFtypAndMoovWithConsistentSizes() {
        val init = Fmp4.initSegment(sps, pps, 640, 480)
        val boxes = topLevelBoxes(init)
        assertEquals(listOf("ftyp", "moov"), boxes.map { it.first })
        assertEquals(init.size, boxes.sumOf { it.second })
    }

    @Test
    fun fragmentHasMoofThenMdatAndDataOffsetPointsAtTheSample() {
        val sample = byteArrayOf(0, 0, 0, 2, 0x65, 1)
        val frag = Fmp4.fragment(7, 9000, 3000, keyframe = true, sample = sample)
        val boxes = topLevelBoxes(frag)
        assertEquals(listOf("moof", "mdat"), boxes.map { it.first })
        assertEquals(frag.size, boxes.sumOf { it.second })
        val moofSize = boxes[0].second
        assertArrayEquals(sample, frag.copyOfRange(moofSize + 8, frag.size))
        // trun data_offset is measured from the start of moof to the first sample byte.
        val trunPos = String(frag, Charsets.ISO_8859_1).indexOf("trun")
        val dataOffset = ByteBuffer.wrap(frag, trunPos + 4 + 4 + 4, 4).int
        assertEquals(moofSize + 8, dataOffset)
    }
}
