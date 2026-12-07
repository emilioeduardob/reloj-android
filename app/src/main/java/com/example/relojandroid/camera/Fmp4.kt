package com.example.relojandroid.camera

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Minimal fragmented MP4 writer for a single H.264 video track, one sample per fragment. */
object Fmp4 {
    const val TIMESCALE = 90_000

    private const val SAMPLE_FLAGS_SYNC = 0x02000000
    private const val SAMPLE_FLAGS_NON_SYNC = 0x01010000

    fun codecString(sps: ByteArray): String =
        "avc1.%02X%02X%02X".format(sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF)

    /** Splits an Annex B buffer into NAL units without their start codes. */
    fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (index of start code, start code length)
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts += i to 3
                    i += 3
                    continue
                }
                if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts += i to 4
                    i += 4
                    continue
                }
            }
            i++
        }
        return starts.mapIndexed { index, (pos, len) ->
            val end = if (index + 1 < starts.size) starts[index + 1].first else data.size
            data.copyOfRange(pos + len, end)
        }.filter { it.isNotEmpty() }
    }

    fun nalType(nal: ByteArray): Int = nal[0].toInt() and 0x1F

    /** Converts an Annex B access unit into length-prefixed (AVCC) NAL units. */
    fun annexBToAvcc(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 16)
        for (nal in splitNalUnits(data)) {
            out.write(ByteBuffer.allocate(4).putInt(nal.size).array())
            out.write(nal)
        }
        return out.toByteArray()
    }

    fun initSegment(sps: ByteArray, pps: ByteArray, width: Int, height: Int): ByteArray {
        val ftyp = box("ftyp", bytes {
            write("isom".toByteArray()); int(1)
            write("isom".toByteArray()); write("iso6".toByteArray()); write("avc1".toByteArray()); write("mp41".toByteArray())
        })

        val mvhd = fullBox("mvhd", 0, 0, bytes {
            int(0); int(0); int(1000); int(0)
            int(0x00010000); short(0x0100); zeros(10)
            matrix(); zeros(24); int(2)
        })
        val tkhd = fullBox("tkhd", 0, 3, bytes {
            int(0); int(0); int(1); int(0); int(0)
            zeros(8); short(0); short(0); short(0); short(0)
            matrix(); int(width shl 16); int(height shl 16)
        })
        val mdhd = fullBox("mdhd", 0, 0, bytes {
            int(0); int(0); int(TIMESCALE); int(0); short(0x55C4); short(0)
        })
        val hdlr = fullBox("hdlr", 0, 0, bytes {
            int(0); write("vide".toByteArray()); zeros(12); write("VideoHandler".toByteArray()); write(0)
        })
        val vmhd = fullBox("vmhd", 0, 1, bytes { short(0); zeros(6) })
        val dinf = box("dinf", fullBox("dref", 0, 0, bytes { int(1); write(fullBox("url ", 0, 1, ByteArray(0))) }))

        val avcC = box("avcC", bytes {
            write(1); write(sps[1].toInt()); write(sps[2].toInt()); write(sps[3].toInt())
            write(0xFF); write(0xE1); short(sps.size); write(sps)
            write(1); short(pps.size); write(pps)
        })
        val avc1 = box("avc1", bytes {
            zeros(6); short(1); zeros(16); short(width); short(height)
            int(0x00480000); int(0x00480000); int(0); short(1); zeros(32); short(0x0018); short(0xFFFF)
            write(avcC)
        })
        val stbl = box("stbl", bytes {
            write(fullBox("stsd", 0, 0, bytes { int(1); write(avc1) }))
            write(fullBox("stts", 0, 0, bytes { int(0) }))
            write(fullBox("stsc", 0, 0, bytes { int(0) }))
            write(fullBox("stsz", 0, 0, bytes { int(0); int(0) }))
            write(fullBox("stco", 0, 0, bytes { int(0) }))
        })
        val minf = box("minf", bytes { write(vmhd); write(dinf); write(stbl) })
        val mdia = box("mdia", bytes { write(mdhd); write(hdlr); write(minf) })
        val trak = box("trak", bytes { write(tkhd); write(mdia) })
        val mvex = box("mvex", fullBox("trex", 0, 0, bytes { int(1); int(1); int(0); int(0); int(0) }))
        val moov = box("moov", bytes { write(mvhd); write(trak); write(mvex) })

        return ftyp + moov
    }

    fun fragment(sequence: Int, decodeTime: Long, duration: Int, keyframe: Boolean, sample: ByteArray): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, bytes { int(sequence) })
        val tfhd = fullBox("tfhd", 0, 0x020000, bytes { int(1) })
        val tfdt = fullBox("tfdt", 1, 0, bytes { long(decodeTime) })

        // trun with data-offset, sample-duration, sample-size and sample-flags present.
        fun trun(dataOffset: Int) = fullBox("trun", 0, 0x000701, bytes {
            int(1); int(dataOffset); int(duration); int(sample.size)
            int(if (keyframe) SAMPLE_FLAGS_SYNC else SAMPLE_FLAGS_NON_SYNC)
        })

        fun moof(dataOffset: Int) =
            box("moof", bytes { write(mfhd); write(box("traf", bytes { write(tfhd); write(tfdt); write(trun(dataOffset)) })) })

        val moofSize = moof(0).size
        return moof(moofSize + 8) + box("mdat", sample)
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray()).put(payload).array()

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(type, ByteBuffer.allocate(4 + payload.size).putInt((version shl 24) or flags).put(payload).array())

    private class Writer : ByteArrayOutputStream() {
        fun int(v: Int) = write(ByteBuffer.allocate(4).putInt(v).array())
        fun long(v: Long) = write(ByteBuffer.allocate(8).putLong(v).array())
        fun short(v: Int) = write(ByteBuffer.allocate(2).putShort(v.toShort()).array())
        fun zeros(n: Int) = write(ByteArray(n))
        fun matrix() = listOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach(::int)
    }

    private fun bytes(block: Writer.() -> Unit): ByteArray = Writer().apply(block).toByteArray()
}
