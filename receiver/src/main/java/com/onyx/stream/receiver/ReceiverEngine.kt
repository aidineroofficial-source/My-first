package com.onyx.stream.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.onyx.stream.common.Proto
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Receives the UDP stream, puts frames back together (asking the phone to re-send any
 * lost pieces), and feeds them to the hardware decoder, which renders each frame the
 * instant it is decoded — no buffering.
 */
class ReceiverEngine(private val onVideoSize: (Int, Int) -> Unit) {

    @Volatile var running = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var host: SocketAddress? = null
    @Volatile var lastVideoMs = 0L

    // stats
    val bytes = AtomicLong()
    val shown = AtomicInteger()
    val drops = AtomicInteger()
    @Volatile var rttMs = -1.0
    @Volatile var decodeMs = 0.0
    @Volatile var videoW = 0
    @Volatile var videoH = 0

    private class Frame(val id: Int, val count: Int, val key: Boolean, val w: Int, val h: Int, val first: Long) {
        val parts = arrayOfNulls<ByteArray>(count)
        var got = 0
        var nackAt = first + 4
        var nacks = 0
        val complete get() = got == count
    }
    private class Item(val csd: ByteArray?, val data: ByteArray, val key: Boolean, val w: Int, val h: Int)

    // net-thread state
    private val frames = HashMap<Int, Frame>()
    private var nextId = -1          // -1 = waiting for a keyframe
    private var headMissingSince = 0L
    private var headNackAt = 0L
    private var lastIdrReq = 0L
    @Volatile private var wantIdr = false

    private val decodeQ = LinkedBlockingQueue<Item>()
    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceChanged = false
    private val audio = AudioOut()

    fun start() {
        running = true
        Thread(::netLoop, "onyx-net").start()
        Thread(::decodeLoop, "onyx-decode").start()
        Thread(::beaconLoop, "onyx-beacon").start()
    }

    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
    }

    fun setSurface(s: Surface?) { surface = s; surfaceChanged = true }

    // ---------------- network ----------------

    private fun netLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = 4 shl 20
            bind(InetSocketAddress(Proto.VIDEO_PORT))
            soTimeout = 2
        }
        sock = s
        val buf = ByteArray(2048)
        val pk = DatagramPacket(buf, buf.size)
        while (running) {
            var got = false
            try {
                pk.length = buf.size
                s.receive(pk)
                got = true
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
                if (!running) break
            }
            val now = SystemClock.uptimeMillis()
            if (got && Proto.isOurs(buf, pk.length)) handle(buf, pk.length, pk.socketAddress, now)
            if (wantIdr) { wantIdr = false; nextId = -1; requestIdr(now) }
            checkTimeouts(now)
        }
        try { s.close() } catch (_: Exception) {}
        audio.release()
    }

    private fun handle(buf: ByteArray, len: Int, from: SocketAddress, now: Long) {
        when (Proto.type(buf)) {
            Proto.T_VIDEO -> {
                if (len < Proto.VIDEO_HDR) return
                host = from
                lastVideoMs = now
                bytes.addAndGet(len.toLong())
                val bb = ByteBuffer.wrap(buf, 0, len)
                val id = bb.getInt(4)
                val idx = bb.getShort(8).toInt() and 0xFFFF
                val count = bb.getShort(10).toInt() and 0xFFFF
                val w = bb.getShort(12).toInt() and 0xFFFF
                val h = bb.getShort(14).toInt() and 0xFFFF
                val key = (buf[3].toInt() and Proto.F_KEY) != 0
                if (count == 0 || idx >= count) return
                if (nextId != -1 && id < nextId) return // already shown or skipped
                val f = frames.getOrPut(id) { Frame(id, count, key, w, h, now) }
                if (f.count != count) return
                if (f.parts[idx] == null) {
                    f.parts[idx] = buf.copyOfRange(Proto.VIDEO_HDR, len)
                    f.got++
                }
                if (nextId == -1 && !key && now - lastIdrReq > 250) requestIdr(now)
                deliverReady()
            }
            Proto.T_AUDIO -> if (len > Proto.AUDIO_HDR) audio.write(buf, Proto.AUDIO_HDR, len - Proto.AUDIO_HDR)
            Proto.T_PONG -> if (len >= 12) {
                val t = ByteBuffer.wrap(buf, 0, len).getLong(4)
                rttMs = (System.nanoTime() - t) / 1e6
            }
            Proto.T_BYE -> { lastVideoMs = 0; frames.clear(); nextId = -1 }
        }
    }

    private fun deliverReady() {
        while (true) {
            if (nextId == -1) {
                var best: Frame? = null
                for (f in frames.values) if (f.key && f.complete && (best == null || f.id < best.id)) best = f
                if (best == null) return
                val bid = best.id
                frames.keys.removeAll { it < bid }
                nextId = bid
            }
            val f = frames[nextId]
            if (f == null || !f.complete) {
                // A newer complete keyframe lets us jump past a stuck frame.
                var k: Frame? = null
                for (x in frames.values) if (x.key && x.complete && x.id > nextId && (k == null || x.id < k.id)) k = x
                if (k == null) return
                drops.addAndGet(k.id - nextId)
                val kid = k.id
                frames.keys.removeAll { it < kid }
                nextId = kid
                continue
            }
            frames.remove(nextId)
            nextId++
            headMissingSince = 0
            submit(f)
        }
    }

    private fun submit(f: Frame) {
        var total = 0
        for (p in f.parts) total += p!!.size
        val all = ByteArray(total)
        var o = 0
        for (p in f.parts) { System.arraycopy(p!!, 0, all, o, p.size); o += p.size }
        if (f.key) {
            if (total < 4) return
            val csdLen = ByteBuffer.wrap(all).getInt(0)
            if (csdLen < 0 || 4 + csdLen > total) return
            val csd = if (csdLen > 0) all.copyOfRange(4, 4 + csdLen) else null
            decodeQ.offer(Item(csd, all.copyOfRange(4 + csdLen, total), true, f.w, f.h))
        } else {
            decodeQ.offer(Item(null, all, false, f.w, f.h))
        }
    }

    private fun checkTimeouts(now: Long) {
        // Ask for missing pieces of any partly-received frame.
        for (f in frames.values) {
            if (!f.complete && now >= f.nackAt && f.nacks < 5) {
                val missing = ArrayList<Int>()
                for (i in 0 until f.count) if (f.parts[i] == null) { missing.add(i); if (missing.size >= 600) break }
                sendNack(f.id, missing)
                f.nackAt = now + 10
                f.nacks++
            }
        }
        if (nextId != -1) {
            val head = frames[nextId]
            if (head == null) {
                // Whole frame missing but newer ones are arriving -> ask for the whole thing.
                var newer = false
                for (k in frames.keys) if (k > nextId) { newer = true; break }
                if (!newer) { headMissingSince = 0 } else {
                    if (headMissingSince == 0L) { headMissingSince = now; headNackAt = now + 3 }
                    if (now >= headNackAt) { sendNack(nextId, null); headNackAt = now + 10 }
                    if (now - headMissingSince > 60) giveUp(now)
                }
            } else if (!head.complete && now - head.first > 60) {
                giveUp(now)
            }
        } else if (lastVideoMs != 0L && now - lastVideoMs < 1000 && now - lastIdrReq > 500) {
            requestIdr(now)
        }
        if (frames.size > 64) frames.values.removeAll { now - it.first > 500 }
    }

    private fun giveUp(now: Long) {
        drops.incrementAndGet()
        nextId = -1
        headMissingSince = 0
        requestIdr(now)
    }

    private fun sendNack(id: Int, missing: List<Int>?) {
        val n = missing?.size ?: 0
        val out = ByteArray(10 + 2 * n)
        Proto.header(out, Proto.T_NACK)
        val bb = ByteBuffer.wrap(out)
        bb.putInt(4, id)
        bb.putShort(8, (if (missing == null) Proto.NACK_ALL else n).toShort())
        var pos = 10
        missing?.forEach { bb.putShort(pos, it.toShort()); pos += 2 }
        sendCtl(out)
    }

    private fun requestIdr(now: Long) {
        lastIdrReq = now
        val out = ByteArray(4); Proto.header(out, Proto.T_IDR)
        sendCtl(out)
    }

    private fun sendCtl(b: ByteArray) {
        val h = host ?: return
        try { sock?.send(DatagramPacket(b, b.size, h)) } catch (_: Exception) {}
    }

    private fun beaconLoop() {
        val name = "Onyx TV (${Build.MODEL})".toByteArray(Charsets.UTF_8)
        val beacon = ByteArray(4 + name.size)
        Proto.header(beacon, Proto.T_BEACON)
        System.arraycopy(name, 0, beacon, 4, name.size)
        val bs = try { DatagramSocket().apply { broadcast = true } } catch (_: Exception) { null }
        val bcast = InetAddress.getByName("255.255.255.255")
        var n = 0
        while (running) {
            if (n % 2 == 0) try { bs?.send(DatagramPacket(beacon, beacon.size, bcast, Proto.DISCOVERY_PORT)) } catch (_: Exception) {}
            if (host != null && SystemClock.uptimeMillis() - lastVideoMs < 3000) {
                val ping = ByteArray(12); Proto.header(ping, Proto.T_PING)
                ByteBuffer.wrap(ping).putLong(4, System.nanoTime())
                sendCtl(ping)
            }
            n++
            try { Thread.sleep(500) } catch (_: InterruptedException) {}
        }
        bs?.close()
    }

    // ---------------- decode ----------------

    private fun makeDecoder(w: Int, h: Int, s: Surface): MediaCodec {
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(w * h, 1 shl 20))
        f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        // Vendor low-latency switches (same ones Moonlight uses): MediaTek, Amlogic, Qualcomm.
        f.setInteger("vdec-lowlatency", 1)
        f.setInteger("vendor.low-latency.enable", 1)
        f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
        f.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
        try {
            c.configure(f, s, null, 0)
        } catch (e: Exception) {
            c.reset()
            val basic = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            basic.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(w * h, 1 shl 20))
            c.configure(basic, s, null, 0)
        }
        c.start()
        return c
    }

    private fun queue(c: MediaCodec, data: ByteArray, flags: Int): Boolean {
        val i = c.dequeueInputBuffer(20_000)
        if (i < 0) return false
        val b = c.getInputBuffer(i) ?: return false
        b.clear()
        if (data.size > b.capacity()) { c.queueInputBuffer(i, 0, 0, 0, 0); return false }
        b.put(data)
        c.queueInputBuffer(i, 0, data.size, System.nanoTime() / 1000, flags)
        return true
    }

    private fun decodeLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        var codec: MediaCodec? = null
        var cw = 0; var ch = 0
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                if (surfaceChanged) {
                    surfaceChanged = false
                    codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
                    codec = null; cw = 0; ch = 0
                    decodeQ.clear()
                    if (surface != null) wantIdr = true
                }
                val item = decodeQ.poll(1, TimeUnit.MILLISECONDS)
                if (item != null) {
                    val s = surface
                    if (item.key && s != null && (codec == null || item.w != cw || item.h != ch)) {
                        codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
                        codec = makeDecoder(item.w, item.h, s)
                        cw = item.w; ch = item.h
                        videoW = cw; videoH = ch
                        onVideoSize(cw, ch)
                        item.csd?.let { queue(codec!!, it, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
                    }
                    val c = codec
                    if (c != null && !queue(c, item.data, 0)) wantIdr = true
                }
                val c = codec
                if (c != null) {
                    while (true) {
                        val o = c.dequeueOutputBuffer(info, 0)
                        if (o >= 0) {
                            c.releaseOutputBuffer(o, true) // show it right now
                            if (info.size > 0 || info.presentationTimeUs > 0) {
                                shown.incrementAndGet()
                                val ms = (System.nanoTime() / 1000 - info.presentationTimeUs) / 1000.0
                                if (ms in 0.0..500.0) decodeMs = decodeMs * 0.9 + ms * 0.1
                            }
                        } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    }
                }
            } catch (e: Exception) {
                codec?.let { try { it.release() } catch (_: Exception) {} }
                codec = null; cw = 0; ch = 0
                wantIdr = true
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
            }
        }
        codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
    }
}

/** Raw PCM playback with a small cushion; drops data if it falls more than 80 ms behind. */
class AudioOut {
    private var track: AudioTrack? = null
    private var writtenFrames = 0L

    private fun create(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(Proto.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val b = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Proto.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(max(minBuf, Proto.AUDIO_CHUNK * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        val t = b.build()
        t.play()
        val silence = ByteArray(Proto.AUDIO_CHUNK * 3) // 15 ms cushion against Wi-Fi jitter
        val n = t.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
        if (n > 0) writtenFrames += n / 4
        return t
    }

    fun write(b: ByteArray, off: Int, len: Int) {
        val t = track ?: try { create().also { track = it } } catch (_: Exception) { return }
        val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val backlog = writtenFrames - played
        if (backlog < 0) writtenFrames = played
        if (backlog > Proto.SAMPLE_RATE * 80 / 1000) return
        val n = t.write(b, off, len, AudioTrack.WRITE_NON_BLOCKING)
        if (n > 0) writtenFrames += n / 4
    }

    fun release() {
        try { track?.release() } catch (_: Exception) {}
        track = null
    }
}
