package com.example.relojandroid.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class RtspProtocolTest {
    @Test
    fun parsesRequestLineAndHeaders() {
        val r = RtspProtocol.parseRequest("DESCRIBE rtsp://h:8554/live RTSP/1.0\r\nCSeq: 3\r\nAccept: application/sdp\r\n\r\n")
        assertNotNull(r)
        assertEquals("DESCRIBE", r!!.method)
        assertEquals("rtsp://h:8554/live", r.uri)
        assertEquals("3", r.cseq)
        assertEquals("application/sdp", r.headers["accept"])
        assertNull(RtspProtocol.parseRequest("GET / HTTP/1.1\r\n\r\n"))
    }

    @Test
    fun digestMatchesKnownAnswer() {
        // MD5(MD5("reloj:reloj:secret"):n0nce:MD5("DESCRIBE:rtsp://h/live")), computed independently.
        assertEquals(
            "e74d70c39a5a6060eec4fa33cc266b83",
            RtspProtocol.digestResponse("reloj", "secret", "n0nce", "DESCRIBE", "rtsp://h/live")
        )
    }

    @Test
    fun acceptsValidDigestAndRejectsWrongPassword() {
        val nonce = "abc123"
        val uri = "rtsp://h/live"
        fun header(password: String) =
            "Digest username=\"reloj\", realm=\"${RtspProtocol.REALM}\", nonce=\"$nonce\", uri=\"$uri\", " +
                "response=\"${RtspProtocol.digestResponse("reloj", password, nonce, "DESCRIBE", uri)}\""
        assertTrue(RtspProtocol.isAuthorized(header("secret"), "reloj", "secret", nonce, "DESCRIBE"))
        assertFalse(RtspProtocol.isAuthorized(header("wrong"), "reloj", "secret", nonce, "DESCRIBE"))
        assertFalse(RtspProtocol.isAuthorized(header("secret"), "reloj", "secret", "othernonce", "DESCRIBE"))
        assertFalse(RtspProtocol.isAuthorized(null, "reloj", "secret", nonce, "DESCRIBE"))
    }

    @Test
    fun acceptsBasicCredentials() {
        val ok = "Basic " + Base64.getEncoder().encodeToString("reloj:secret".toByteArray())
        val bad = "Basic " + Base64.getEncoder().encodeToString("reloj:nope".toByteArray())
        assertTrue(RtspProtocol.isAuthorized(ok, "reloj", "secret", "n", "PLAY"))
        assertFalse(RtspProtocol.isAuthorized(bad, "reloj", "secret", "n", "PLAY"))
        assertFalse(RtspProtocol.isAuthorized("Basic !!!", "reloj", "secret", "n", "PLAY"))
    }

    @Test
    fun parsesInterleavedTransport() {
        assertEquals(0, RtspProtocol.interleavedChannel("RTP/AVP/TCP;unicast;interleaved=0-1"))
        assertEquals(4, RtspProtocol.interleavedChannel("RTP/AVP/TCP;unicast;interleaved=4-5"))
        assertNull(RtspProtocol.interleavedChannel("RTP/AVP;unicast;client_port=5000-5001"))
        assertNull(RtspProtocol.interleavedChannel(null))
    }

    @Test
    fun sdpCarriesParameterSets() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1f, 0x01)
        val pps = byteArrayOf(0x68, 0x01)
        val sdp = RtspProtocol.sdp("10.0.0.2", H264Init(1, "avc1.42001f", 640, 480, ByteArray(0), sps, pps))
        assertTrue(sdp.contains("m=video 0 RTP/AVP 96"))
        assertTrue(sdp.contains("profile-level-id=42001f"))
        assertTrue(sdp.contains("sprop-parameter-sets=${Base64.getEncoder().encodeToString(sps)},${Base64.getEncoder().encodeToString(pps)}"))
        assertTrue(sdp.endsWith("\r\n"))
    }
}
