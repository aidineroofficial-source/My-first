package com.onyx.stream.common

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Wire format shared by the phone (host) and the TV (receiver). All numbers big-endian. */
object Proto {
    const val VIDEO_PORT = 48100      // receiver listens here for video/audio
    const val DISCOVERY_PORT = 48101  // receiver broadcasts beacons here

    /**
     * Video packet header (32 bytes):
     * 0 magic(2) 2 type(1) 3 flags(1) 4 frameId(4) 8 gIdx(2) 10 gCount(2)
     * 12 blockIdx(1) 13 blockCount(1) 14 k(2) 16 m(2) 18 shard(2) 20 w(2) 22 h(2)
     * 24 frameLen(4) 28 blockOffset(4)   then exactly SHARD bytes of payload.
     */
    const val VIDEO_HDR = 32
    const val SHARD = 1200
    const val AUDIO_HDR = 8    // magic(2) type(1) flags(1) seq(4)

    const val T_VIDEO = 1
    const val T_AUDIO = 2
    const val T_NACK = 3   // rx->host: frameId(4) n(2) idx(2)*n   (n=NACK_ALL: resend whole frame)
    const val T_IDR = 4    // rx->host: please send a keyframe
    const val T_PING = 5   // rx->host: time(8), host echoes as PONG
    const val T_PONG = 6
    const val T_BYE = 7    // host->rx: stream ended
    const val T_BEACON = 8 // rx broadcast: name (utf-8) from byte 4

    const val F_KEY = 1
    const val F_HEVC = 2
    /** flags bits 2-3: TV frame pacing. 0 lowest latency, 1 balanced, 2 smoothest */
    fun pacingOf(flags: Int) = (flags shr 2) and 3
    const val MAX_K = 200

    /** DSCP marks so Wi-Fi (WMM) puts our traffic in the fast queues, like Sunshine's dscp_tagging. */
    const val TOS_VIDEO = 0x88 // AF41 -> video queue
    const val TOS_AUDIO = 0xC0 // CS6  -> voice queue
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
