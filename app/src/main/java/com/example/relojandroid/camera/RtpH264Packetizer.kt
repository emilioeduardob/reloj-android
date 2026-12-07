package com.example.relojandroid.camera

import java.nio.ByteBuffer

/**
 * Packs H.264 access units into RTP packets (RFC 6184, packetization-mode 1: single NAL unit
 * and FU-A). Pure and stateful only in the sequence number, so it is easy to unit test.
 */
class RtpH264Packetizer(
    private val ssrc: Int,
    private val maxPayload: Int = 1400,
    startSequence: Int = 0
) {
    private var sequence = startSequence and 0xFFFF

    /** Converts a presentation time in microseconds to the 90 kHz RTP clock. */
    fun timestampFor(ptsUs: Long): Long = (ptsUs * 9 / 100) and 0xFFFFFFFFL

    /**
     * Packets for one access unit. [nals] are NAL units without start codes. SPS/PPS are
     * prepended on keyframes when [sps]/[pps] are given and the unit does not carry them.
     */
    fun packetize(nals: List<ByteArray>, ptsUs: Long, keyframe: Boolean, sps: ByteArray? = null, pps: ByteArray? = null): List<ByteArray> {
        val units = ArrayList<ByteArray>(nals.size + 2)
        if (keyframe) {
            val types = nals.map { Fmp4.nalType(it) }
            if (7 !in types && sps != null && sps.isNotEmpty()) units += sps
            if (8 !in types && pps != null && pps.isNotEmpty()) units += pps
        }
        units += nals.filter { it.isNotEmpty() }
        val timestamp = timestampFor(ptsUs)
        val out = ArrayList<ByteArray>()
        units.forEachIndexed { index, nal ->
            val last = index == units.lastIndex
            if (nal.size <= maxPayload) {
                out += packet(timestamp, last, nal, 0, nal.size, null)
            } else {
                val header = nal[0].toInt()
                val indicator = (header and 0xE0) or 28
                val type = header and 0x1F
                var offset = 1
                val chunk = maxPayload - 2
                while (offset < nal.size) {
                    val len = minOf(chunk, nal.size - offset)
                    val start = offset == 1
                    val end = offset + len == nal.size
                    val fuHeader = (if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type
                    out += packet(timestamp, last && end, nal, offset, len, byteArrayOf(indicator.toByte(), fuHeader.toByte()))
                    offset += len
                }
            }
        }
        return out
    }

    private fun packet(timestamp: Long, marker: Boolean, data: ByteArray, offset: Int, len: Int, prefix: ByteArray?): ByteArray {
        val extra = prefix?.size ?: 0
        val buf = ByteBuffer.allocate(12 + extra + len)
        buf.put(0x80.toByte())
        buf.put(((if (marker) 0x80 else 0) or PAYLOAD_TYPE).toByte())
        buf.putShort(sequence.toShort())
        sequence = (sequence + 1) and 0xFFFF
        buf.putInt(timestamp.toInt())
        buf.putInt(ssrc)
        if (prefix != null) buf.put(prefix)
        buf.put(data, offset, len)
        return buf.array()
    }

    companion object {
        const val PAYLOAD_TYPE = 96
    }
}
