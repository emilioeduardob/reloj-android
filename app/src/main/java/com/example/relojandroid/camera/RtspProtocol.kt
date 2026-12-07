package com.example.relojandroid.camera

import java.security.MessageDigest
import java.util.Base64

class RtspRequest(val method: String, val uri: String, val headers: Map<String, String>) {
    val cseq: String get() = headers["cseq"] ?: "0"
}

/** Pure helpers for the RTSP server: parsing, Digest/Basic auth and SDP. */
object RtspProtocol {
    const val REALM = "reloj"

    /** Parses the request line and headers (without the trailing blank line). Header names are lowercased. */
    fun parseRequest(text: String): RtspRequest? {
        val lines = text.split("\r\n", "\n").filter { it.isNotEmpty() }
        val first = lines.firstOrNull()?.split(" ") ?: return null
        if (first.size < 3 || !first[2].startsWith("RTSP/")) return null
        val headers = HashMap<String, String>()
        lines.drop(1).forEach {
            val i = it.indexOf(':')
            if (i > 0) headers[it.substring(0, i).trim().lowercase()] = it.substring(i + 1).trim()
        }
        return RtspRequest(first[0].uppercase(), first[1], headers)
    }

    /** Parses `Transport: RTP/AVP/TCP;unicast;interleaved=0-1` and returns the RTP channel, or null if not TCP interleaved. */
    fun interleavedChannel(transport: String?): Int? {
        if (transport == null) return null
        val parts = transport.split(";").map { it.trim() }
        if (parts.none { it.startsWith("RTP/AVP/TCP", ignoreCase = true) }) return null
        val value = parts.firstOrNull { it.startsWith("interleaved=") }?.removePrefix("interleaved=") ?: return 0
        return value.substringBefore('-').toIntOrNull()
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun digestResponse(user: String, password: String, nonce: String, method: String, uri: String): String =
        md5("${md5("$user:$REALM:$password")}:$nonce:${md5("$method:$uri")}")

    fun parseAuthParams(header: String): Map<String, String> {
        val body = header.substringAfter(' ', "")
        val regex = Regex("""(\w+)=(?:"([^"]*)"|([^,\s]*))""")
        return regex.findAll(body).associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
    }

    /** True when the Authorization header proves knowledge of the credentials (Digest or Basic). */
    fun isAuthorized(header: String?, user: String, password: String, nonce: String, method: String): Boolean {
        if (header == null) return false
        return when {
            header.startsWith("Digest ", ignoreCase = true) -> {
                val p = parseAuthParams(header)
                p["username"] == user && p["nonce"] == nonce && p["realm"] == REALM &&
                    p["response"].equals(digestResponse(user, password, nonce, method, p["uri"] ?: ""), ignoreCase = true)
            }
            header.startsWith("Basic ", ignoreCase = true) -> try {
                String(Base64.getDecoder().decode(header.substring(6).trim())) == "$user:$password"
            } catch (_: IllegalArgumentException) {
                false
            }
            else -> false
        }
    }

    fun sdp(host: String, init: H264Init): String {
        val encoder = Base64.getEncoder()
        val profileLevel = if (init.sps.size >= 4) init.sps.copyOfRange(1, 4).joinToString("") { "%02x".format(it) } else "42001f"
        return listOf(
            "v=0",
            "o=- 0 0 IN IP4 $host",
            "s=reloj",
            "c=IN IP4 0.0.0.0",
            "t=0 0",
            "a=control:*",
            "m=video 0 RTP/AVP ${RtpH264Packetizer.PAYLOAD_TYPE}",
            "a=rtpmap:${RtpH264Packetizer.PAYLOAD_TYPE} H264/90000",
            "a=fmtp:${RtpH264Packetizer.PAYLOAD_TYPE} packetization-mode=1;profile-level-id=$profileLevel;" +
                "sprop-parameter-sets=${encoder.encodeToString(init.sps)},${encoder.encodeToString(init.pps)}",
            "a=control:trackID=0"
        ).joinToString("\r\n") + "\r\n"
    }
}
