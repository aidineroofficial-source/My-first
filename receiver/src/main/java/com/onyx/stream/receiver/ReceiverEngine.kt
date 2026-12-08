package com.onyx.stream.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import com.onyx.stream.common.Proto
import com.onyx.stream.common.ReedSolomon
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Receives the UDP stream, rebuilds lost packets with Reed-Solomon FEC (asking the phone to
 * re-send only if FEC can't cover it), and feeds the hardware decoder in low-latency mode.
 */
class ReceiverEngine(private val onVideoSize: (Int, Int) -> Unit) {

    @Volatile var running = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var host: SocketAddress? = null
    @Volatile var lastVideoMs = 0L
    @Volatile private var lastAnyMs = 0L
    /** Last time the phone answered at all (video, audio or ping reply). */
    @Volatile var lastContactMs = 0L

    /** Connected = phone still answering, even if the picture is still and no new frames come. */
    fun isLive(now: Long) = lastVideoMs != 0L && now - lastContactMs < 4000

    // stats
    val bytes = AtomicLong()
    val shown = AtomicInteger()
    val drops = AtomicInteger()
    val fecFixed = AtomicInteger()
    val paceDrops = AtomicInteger()
    @Volatile var rttMs = -1.0
    @Volatile var decodeMs = 0.0
    @Volatile var videoW = 0
    @Volatile var videoH = 0
    @Volatile var hevc = false
    @Volatile var mode = 1

    private class Block(val k: Int, val m: Int, val offset: Int, val gStart: Int) {
        val shards = arrayOfNulls<ByteArray>(k + m)
        var got = 0
        var dataGot = 0
        var done = false
    }

    private class Frame(val id: Int, val gCount: Int, val blockCount: Int, val flags: Int,
                        val w: Int, val h: Int, val len: Int, val first: Long) {
        val blocks = arrayOfNulls<Block>(blockCount)
        var doneBlocks = 0
        var nackAt = first + 4
        var nacks = 0
        val key get() = (flags and Proto.F_KEY) != 0
        val complete get() = doneBlocks == blockCount
    }

    private class Item(val csd: ByteArray?, val data: ByteArray, val key: Boolean, val w: Int, val h: Int, val hevc: Boolean)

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
    private val presenter = Presenter()

    fun start() {
        running = true
        presenter.start()
        Thread(::netLoop, "onyx-net").start()
        Thread(::decodeLoop, "onyx-decode").start()
        Thread(::beaconLoop, "onyx-beacon").start()
    }

    fun stop() {
        running = false
        presenter.stop()
        try { sock?.close() } catch (_: Exception) {}
    }

    fun setSurface(s: Surface?) { surface = s; surfaceChanged = true }

    // ---------------- network ----------------

    private fun netLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = 8 shl 20
            bind(InetSocketAddress(Proto.VIDEO_PORT))
            soTimeout = 2
            try { trafficClass = Proto.TOS_VIDEO } catch (_: Exception) {}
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
            Proto.T_VIDEO -> onVideo(buf, len, from, now)
            Proto.T_AUDIO -> {
                lastAnyMs = now; lastContactMs = now
                if (len > Proto.AUDIO_HDR) audio.write(buf, Proto.AUDIO_HDR, len - Proto.AUDIO_HDR)
            }
            Proto.T_PONG -> if (len >= 12) {
                val t = ByteBuffer.wrap(buf, 0, len).getLong(4)
                rttMs = (System.nanoTime() - t) / 1e6
                lastAnyMs = now; lastContactMs = now
            }
            Proto.T_BYE -> { lastVideoMs = 0; lastAnyMs = 0; lastContactMs = 0; frames.clear(); nextId = -1 }
        }
    }

    private fun onVideo(buf: ByteArray, len: Int, from: SocketAddress, now: Long) {
        if (len < Proto.VIDEO_HDR + 1) return
        host = from
        lastVideoMs = now; lastAnyMs = now; lastContactMs = now
        bytes.addAndGet(len.toLong())
        val bb = ByteBuffer.wrap(buf, 0, len)
        val flags = buf[3].toInt() and 0xFF
        val id = bb.getInt(4)
        val gIdx = bb.getShort(8).toInt() and 0xFFFF
        val gCount = bb.getShort(10).toInt() and 0xFFFF
        val bIdx = buf[12].toInt() and 0xFF
        val bCount = buf[13].toInt() and 0xFF
        val k = bb.getShort(14).toInt() and 0xFFFF
        val m = bb.getShort(16).toInt() and 0xFFFF
        val shard = bb.getShort(18).toInt() and 0xFFFF
        val w = bb.getShort(20).toInt() and 0xFFFF
        val h = bb.getShort(22).toInt() and 0xFFFF
        val fLen = bb.getInt(24)
        val bOff = bb.getInt(28)
        if (bCount == 0 || bIdx >= bCount || k == 0 || shard >= k + m) return
        if (nextId != -1 && id < nextId) return // already shown or skipped
        mode = Proto.pacingOf(flags)

        val f = frames.getOrPut(id) { Frame(id, gCount, bCount, flags, w, h, fLen, now) }
        if (f.blockCount != bCount) return
        val b = f.blocks[bIdx] ?: Block(k, m, bOff, gIdx - shard).also { f.blocks[bIdx] = it }
        if (b.done || b.shards[shard] != null) return
        val body = ByteArray(Proto.SHARD)
        System.arraycopy(buf, Proto.VIDEO_HDR, body, 0, min(Proto.SHARD, len - Proto.VIDEO_HDR))
        b.shards[shard] = body
        b.got++
        if (shard < k) b.dataGot++
        if (b.got >= b.k) {
            if (b.dataGot < b.k) {
                if (ReedSolomon.decode(b.shards, b.k, b.m, Proto.SHARD)) fecFixed.incrementAndGet() else return
            }
            b.done = true
            f.doneBlocks++
        }
        if (nextId == -1 && !f.key && now - lastIdrReq > 250) requestIdr(now)
        deliverReady()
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
        val all = ByteArray(f.len)
        for (b in f.blocks) {
            b ?: return
            for (i in 0 until b.k) {
                val off = b.offset + i * Proto.SHARD
                if (off >= f.len) break
                System.arraycopy(b.shards[i]!!, 0, all, off, min(Proto.SHARD, f.len - off))
            }
        }
        val isHevc = (f.flags and Proto.F_HEVC) != 0
        if (f.key) {
            if (all.size < 4) return
            val csdLen = ByteBuffer.wrap(all).getInt(0)
            if (csdLen < 0 || 4 + csdLen > all.size) return
            val csd = if (csdLen > 0) all.copyOfRange(4, 4 + csdLen) else null
            decodeQ.offer(Item(csd, all.copyOfRange(4 + csdLen, all.size), true, f.w, f.h, isHevc))
        } else {
            decodeQ.offer(Item(null, all, false, f.w, f.h, isHevc))
        }
    }

    private fun checkTimeouts(now: Long) {
        // Only ask for re-sends when FEC can't cover the loss.
        for (f in frames.values) {
            if (f.complete || now < f.nackAt || f.nacks >= 5) continue
            var wholeMissing = false
            val ask = ArrayList<Int>()
            for (b in f.blocks) {
                if (b == null) { wholeMissing = true; continue }
                if (b.done) continue
                var need = b.k - b.got
                for (i in 0 until b.k + b.m) {
                    if (need <= 0 || ask.size >= 600) break
                    if (b.shards[i] == null) { ask.add(b.gStart + i); need-- }
                }
            }
            if (wholeMissing) sendNack(f.id, null) else if (ask.isNotEmpty()) sendNack(f.id, ask)
            f.nackAt = now + 10
            f.nacks++
        }
        if (nextId != -1) {
            val head = frames[nextId]
            if (head == null) {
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
            // waiting for a keyframe while frames are arriving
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
            if (n % 4 == 0) try { bs?.send(DatagramPacket(beacon, beacon.size, bcast, Proto.DISCOVERY_PORT)) } catch (_: Exception) {}
            // Keep pinging while a phone is around, even if the picture is still (no new frames).
            if (host != null && SystemClock.uptimeMillis() - lastAnyMs < 60_000) {
                val ping = ByteArray(12); Proto.header(ping, Proto.T_PING)
                ByteBuffer.wrap(ping).putLong(4, System.nanoTime())
                sendCtl(ping)
            }
            n++
            try { Thread.sleep(250) } catch (_: InterruptedException) {}
        }
        bs?.close()
    }

    // ---------------- decode ----------------

    private fun makeDecoder(w: Int, h: Int, isHevc: Boolean, s: Surface): MediaCodec {
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val c = MediaCodec.createDecoderByType(mime)
        val f = MediaFormat.createVideoFormat(mime, w, h)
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
            val basic = MediaFormat.createVideoFormat(mime, w, h)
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

    private fun releaseCodec(c: MediaCodec?) {
        presenter.detach()
        c ?: return
        try { c.stop() } catch (_: Exception) {}
        try { c.release() } catch (_: Exception) {}
    }

    private fun decodeLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        var codec: MediaCodec? = null
        var cw = 0; var ch = 0; var cHevc = false
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                if (surfaceChanged) {
                    surfaceChanged = false
                    releaseCodec(codec)
                    codec = null; cw = 0; ch = 0
                    decodeQ.clear()
                    if (surface != null) wantIdr = true
                }
                val item = decodeQ.poll(1, TimeUnit.MILLISECONDS)
                if (item != null) {
                    val s = surface
                    if (item.key && s != null && (codec == null || item.w != cw || item.h != ch || item.hevc != cHevc)) {
                        releaseCodec(codec)
                        codec = makeDecoder(item.w, item.h, item.hevc, s)
                        cw = item.w; ch = item.h; cHevc = item.hevc
                        videoW = cw; videoH = ch; hevc = cHevc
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
                            if (info.size > 0 || info.presentationTimeUs > 0) {
                                val ms = (System.nanoTime() / 1000 - info.presentationTimeUs) / 1000.0
                                if (ms in 0.0..500.0) decodeMs = decodeMs * 0.9 + ms * 0.1
                            }
                            presenter.onOutput(c, o, mode)
                        } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    }
                }
            } catch (e: Exception) {
                releaseCodec(codec)
                codec = null; cw = 0; ch = 0
                wantIdr = true
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
            }
        }
        releaseCodec(codec)
    }

    /**
     * Frame pacing like Moonlight's options.
     * 0 = lowest latency: show the instant it's decoded.
     * 1 = balanced: on each TV refresh show the newest frame (drop older), no tearing/judder.
     * 2 = smoothest: on each TV refresh show the next frame in order (up to 2 buffered).
     */
    private inner class Presenter {
        private val lock = Any()
        private val q = ArrayDeque<Int>()
        private var codec: MediaCodec? = null
        private var thread: HandlerThread? = null
        @Volatile private var active = false
        private val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!active) return
                vsync()
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        fun start() {
            val t = HandlerThread("onyx-vsync", Process.THREAD_PRIORITY_URGENT_DISPLAY)
            t.start(); thread = t
            active = true
            Handler(t.looper).post { Choreographer.getInstance().postFrameCallback(cb) }
        }

        fun stop() { active = false; detach(); thread?.quitSafely() }

        fun onOutput(c: MediaCodec, idx: Int, m: Int) {
            if (m == 0) {
                synchronized(lock) { flushLocked(true) }
                c.releaseOutputBuffer(idx, true); shown.incrementAndGet()
                return
            }
            synchronized(lock) {
                codec = c
                q.addLast(idx)
                // Never hold more than a few buffers or the decoder would stall.
                while (q.size > 3) { c.releaseOutputBuffer(q.removeFirst(), false); paceDrops.incrementAndGet() }
            }
        }

        private fun vsync() {
            synchronized(lock) {
                val c = codec ?: return
                if (q.isEmpty()) return
                try {
                    if (mode == 2) {
                        c.releaseOutputBuffer(q.removeFirst(), true)
                    } else {
                        while (q.size > 1) { c.releaseOutputBuffer(q.removeFirst(), false); paceDrops.incrementAndGet() }
                        c.releaseOutputBuffer(q.removeFirst(), true)
                    }
                    shown.incrementAndGet()
                } catch (_: Exception) { q.clear() }
            }
        }

        private fun flushLocked(render: Boolean) {
            val c = codec ?: run { q.clear(); return }
            while (q.isNotEmpty()) {
                try { c.releaseOutputBuffer(q.removeFirst(), render) } catch (_: Exception) { q.clear() }
            }
        }

        fun detach() { synchronized(lock) { q.clear(); codec = null } }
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
