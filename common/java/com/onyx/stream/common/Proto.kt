package com.onyx.stream.common

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Wire format shared by the phone (host) and the TV (receiver). All numbers big-endian. */
object Proto {
    const val VIDEO_PORT = 48100      // receiver listens here for video/audio
    const val DISCOVERY_PORT = 48101  // receiver broadcasts beacons here

    const val VIDEO_HDR = 16   // magic(2) type(1) flags(1) frameId(4) idx(2) count(2) w(2) h(2)
    const val AUDIO_HDR = 8    // magic(2) type(1) flags(1) seq(4)
    const val MAX_PAYLOAD = 1200

    const val T_VIDEO = 1
    const val T_AUDIO = 2
    const val T_NACK = 3   // rx->host: frameId(4) n(2) idx(2)*n   (n=NACK_ALL: resend whole frame)
    const val T_IDR = 4    // rx->host: please send a keyframe
    const val T_PING = 5   // rx->host: time(8), host echoes as PONG
    const val T_PONG = 6
    const val T_BYE = 7    // host->rx: stream ended
    const val T_BEACON = 8 // rx broadcast: name (utf-8) from byte 4

    const val F_KEY = 1
    const val NACK_ALL = 0xFFFF

    const val SAMPLE_RATE = 48000
    const val AUDIO_CHUNK = 960 // 5 ms of 16-bit stereo

    fun isOurs(b: ByteArray, len: Int) = len >= 4 && b[0] == 0x4F.toByte() && b[1] == 0x4E.toByte()
    fun type(b: ByteArray) = b[2].toInt()

    fun header(out: ByteArray, type: Int, flags: Int = 0) {
        out[0] = 0x4F; out[1] = 0x4E; out[2] = type.toByte(); out[3] = flags.toByte()
    }

    fun localIPv4(): String? {
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in Collections.list(all)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
                }
            }
        } catch (_: Exception) {}
        return null
    }
}
