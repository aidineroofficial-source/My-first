package com.onyx.stream.host

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Display
import com.onyx.stream.common.Proto
import com.onyx.stream.common.ReedSolomon
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Captures the phone screen (and game sound), encodes it with the hardware H.264 encoder
 * tuned for lowest latency, and sends it over UDP to the TV. Lost packets are re-sent on
 * request (NACK) so a drop costs a few ms instead of a smeared picture.
 */
class StreamService : Service() {

    companion object {
        @Volatile var running = false
        @Volatile var status = "Not streaming"
        const val ACTION_STOP = "com.onyx.stream.host.STOP"
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    @Volatile private var sock: DatagramSocket? = null
    private lateinit var dest: InetSocketAddress
    private val history = arrayOfNulls<Array<ByteArray>>(256)
    private var frameId = 0
    private val idrRequested = AtomicBoolean(false)
    @Volatile private var needReconfig = false
    @Volatile private var lastContact = 0L
    @Volatile private var curW = 0
    @Volatile private var curH = 0
    private val bytesSent = AtomicLong()
    private var maxW = 1920
    private var maxH = 1080
    private var bitrate = 20_000_000
    private var audio = true
    private var ip = ""
    private var hevc = false
    private var fps = 60
    private var fecPct = 20
    private var pacing = true
    private var paceMbps = 300
    private var tvMode = 1
    private var nativeRes = false
    private var crop = false
    @Volatile private var audioSock: DatagramSocket? = null
    private val threads = ArrayList<Thread>()
    private val wifiLocks = ArrayList<WifiManager.WifiLock>()
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf(); return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val code = intent.getIntExtra("code", 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra("data", Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
        ip = intent.getStringExtra("ip") ?: ""
        maxW = intent.getIntExtra("maxW", 1920)
        maxH = intent.getIntExtra("maxH", 1080)
        bitrate = intent.getIntExtra("bitrate", 20_000_000)
        hevc = intent.getBooleanExtra("hevc", false)
        fps = intent.getIntExtra("fps", 60)
        fecPct = intent.getIntExtra("fec", 20)
        pacing = intent.getBooleanExtra("pacing", true)
        tvMode = intent.getIntExtra("tvMode", 1)
        nativeRes = intent.getBooleanExtra("native", false)
        crop = intent.getBooleanExtra("crop", false)
        // H.264 on TV chips tops out around 1080p; bigger pictures need HEVC.
        if (!hevc && (maxW > 1920 || maxH > 1080 || nativeRes)) { maxW = 1920; maxH = 1080; nativeRes = false }
        audio = intent.getBooleanExtra("audio", true) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        goForeground()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { mpm.getMediaProjection(code, data!!) } catch (e: Exception) { null }
        if (p == null) {
            status = "Couldn't start screen capture. Try again."
            stopSelf(); return START_NOT_STICKY
        }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, main)

        try {
            dest = InetSocketAddress(InetAddress.getByName(ip), Proto.VIDEO_PORT)
            sock = DatagramSocket().apply {
                sendBufferSize = 8 shl 20
                receiveBufferSize = 1 shl 20
                soTimeout = 500
                try { trafficClass = Proto.TOS_VIDEO } catch (_: Exception) {}
            }
            audioSock = DatagramSocket().apply {
                try { trafficClass = Proto.TOS_AUDIO } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            status = "Bad TV address: $ip"
            stopSelf(); return START_NOT_STICKY
        }

        running = true
        status = "Starting…"
        lockWifi()
        startThread("video") { videoLoop(p) }
        startThread("control") { controlLoop() }
        if (audio && Build.VERSION.SDK_INT >= 29) startThread("audio") { audioLoop(p) }
        watchRotation()
        main.post(statusTick)
        return START_NOT_STICKY
    }

    private fun startThread(name: String, body: () -> Unit) {
        val t = Thread({
            try { body() } catch (e: Exception) {
                status = "Error ($name): ${e.message}"
                main.post { stopSelf() }
            }
        }, "onyx-$name")
        threads.add(t); t.start()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("stream", "Streaming", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(this, 0,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "stream")
            .setContentTitle("Onyx Stream")
            .setContentText("Streaming to your TV")
            .setSmallIcon(R.drawable.ic_stream)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stopPi).build())
            .build()
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (audio && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(1, n, type)
        } catch (e: Exception) {
            audio = false
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        }
    }

    @Suppress("DEPRECATION")
    private fun lockWifi() {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        try {
            wifiLocks.add(wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "onyx-hp").apply { acquire() })
            if (Build.VERSION.SDK_INT >= 29)
                wifiLocks.add(wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "onyx-ll").apply { acquire() })
        } catch (_: Exception) {}
    }

    // ---------- sizing / rotation ----------

    private fun displaySize(): Point {
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val pt = Point()
        @Suppress("DEPRECATION") d.getRealSize(pt)
        return pt
    }

    /** What we encode: always a 16:9 landscape picture that matches the TV, so it fills the screen. */
    private fun outSize(): Pair<Int, Int> {
        if (nativeRes) {
            val pt = displaySize()
            val long = max(pt.x, pt.y)
            return (long / 16 * 16) to ((long * 9 / 16) / 16 * 16)
        }
        return maxW to maxH
    }

    /** Capture size for crop mode: phone's shape, scaled so its short side matches the output height. */
    private fun srcSize(outH: Int): Pair<Int, Int> {
        val pt = displaySize()
        val sc = min(1f, outH.toFloat() / min(pt.x, pt.y))
        return (((pt.x * sc).toInt()) and 1.inv()) to (((pt.y * sc).toInt()) and 1.inv())
    }

    private var gl: GlCropper? = null

    private fun watchRotation() {
        val dm = getSystemService(DisplayManager::class.java)
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) {
                if (id != Display.DEFAULT_DISPLAY) return
                // Fit mode: Android letterboxes the rotated screen into our fixed 16:9 picture by
                // itself, so nothing restarts. Crop mode: just resize the capture, encoder untouched.
                val g = gl ?: return
                val (sw, sh) = srcSize(curH)
                g.setSource(sw, sh)
                try { vd?.resize(sw, sh, resources.displayMetrics.densityDpi) } catch (_: Exception) {}
            }
        }
        dm.registerDisplayListener(l, main)
        displayListener = l
    }

    // ---------- video ----------

    private val mime get() = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

    private fun encoderFormat(w: Int, h: Int, extras: Boolean): MediaFormat {
        val f = MediaFormat.createVideoFormat(mime, w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)            // keyframes on demand instead
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000) // keep frames coming on still screens
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())   // cap capture rate to chosen fps
        if (extras) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) // like Sunshine
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)                  // realtime
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)          // clock the encoder up
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)              // no reordering delay
            f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
            if (hevc) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            } else {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            }
        }
        return f
    }

    private fun makeEncoder(w: Int, h: Int): MediaCodec {
        val c = MediaCodec.createEncoderByType(mime)
        try {
            c.configure(encoderFormat(w, h, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.reset()
            c.configure(encoderFormat(w, h, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return c
    }

    private fun videoLoop(p: MediaProjection) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val dpi = resources.displayMetrics.densityDpi
        val info = MediaCodec.BufferInfo()
        while (running) {
            val (w, h) = outSize()
            val codec = makeEncoder(w, h)
            val surface = codec.createInputSurface()
            codec.start()
            curW = w; curH = h; needReconfig = false
            if (crop) {
                val (sw, sh) = srcSize(h)
                val g = GlCropper(surface, w, h, sw, sh)
                gl = g
                vd = p.createVirtualDisplay("OnyxStream", sw, sh, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, g.inputSurface, null, null)
            } else {
                // Zero-copy: screen goes straight into the encoder, letterboxed into 16:9.
                vd = p.createVirtualDisplay("OnyxStream", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
            }
            var csd: ByteArray? = null

            while (running && !needReconfig) {
                if (idrRequested.getAndSet(false)) {
                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
                val idx = codec.dequeueOutputBuffer(info, 5_000)
                if (idx >= 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size); buf.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            csd = data
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            sendFrame(data, key, csd, w, h)
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && csd == null) {
                    val f = codec.outputFormat
                    val a = f.getByteBuffer("csd-0"); val b = f.getByteBuffer("csd-1")
                    if (a != null) {
                        val out = ByteArray(a.remaining() + (b?.remaining() ?: 0))
                        a.get(out, 0, a.remaining().also { }); b?.get(out, out.size - b.remaining(), b.remaining())
                        csd = out
                    }
                }
            }
            try { vd?.release() } catch (_: Exception) {}
            vd = null
            gl?.release(); gl = null
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            surface.release()
        }
    }

    /**
     * Split the frame into 1200-byte shards, group them into FEC blocks (<=200 data shards),
     * add Reed-Solomon parity (fecPct %), then send with Sunshine-style 1 ms pacing groups.
     */
    private fun sendFrame(data: ByteArray, key: Boolean, csd: ByteArray?, w: Int, h: Int) {
        val payload = if (key) {
            val c = csd ?: ByteArray(0)
            val out = ByteArray(4 + c.size + data.size)
            ByteBuffer.wrap(out).putInt(c.size).put(c).put(data)
            out
        } else data
        if (payload.isEmpty()) return
        val S = Proto.SHARD
        val totalData = (payload.size + S - 1) / S
        val maxK = if (fecPct > 0) min(Proto.MAX_K, 255 * 100 / (100 + fecPct)) else Proto.MAX_K
        val blocks = (totalData + maxK - 1) / maxK
        if (blocks > 255) return
        val id = frameId++
        val flags = (if (key) Proto.F_KEY else 0) or (if (hevc) Proto.F_HEVC else 0) or (tvMode shl 2)

        // Work out each block's size first so every packet can carry the frame's total count.
        val ks = IntArray(blocks); val ms = IntArray(blocks)
        var left = totalData
        for (bI in 0 until blocks) {
            val k = (left + (blocks - bI) - 1) / (blocks - bI)   // spread evenly
            ks[bI] = k; left -= k
            ms[bI] = if (fecPct > 0) max(1, (k * fecPct + 99) / 100) else 0
        }
        val gCount = ks.sum() + ms.sum()
        val pkts = ArrayList<ByteArray>(gCount)
        var shardStart = 0
        for (bI in 0 until blocks) {
            val k = ks[bI]; val m = ms[bI]
            val offset = shardStart * S
            val dataShards = Array(k) { i ->
                val off = offset + i * S
                val sh = ByteArray(S)
                System.arraycopy(payload, off, sh, 0, min(S, payload.size - off))
                sh
            }
            val parity = if (m > 0) ReedSolomon.encode(dataShards, m) else emptyArray()
            for (sI in 0 until k + m) {
                val body = if (sI < k) dataShards[sI] else parity[sI - k]
                val p = ByteArray(Proto.VIDEO_HDR + S)
                Proto.header(p, Proto.T_VIDEO, flags)
                ByteBuffer.wrap(p).apply {
                    position(4)
                    putInt(id)
                    putShort(pkts.size.toShort()); putShort(gCount.toShort())
                    put(bI.toByte()); put(blocks.toByte())
                    putShort(k.toShort()); putShort(m.toShort()); putShort(sI.toShort())
                    putShort(w.toShort()); putShort(h.toShort())
                    putInt(payload.size); putInt(offset)
                    put(body)
                }
                pkts.add(p)
            }
            shardStart += k
        }
        val arr = pkts.toTypedArray()
        history[id and 255] = arr
        sendPaced(arr)
    }

    /** Sunshine-style pacing: send in 1 ms groups so the Wi-Fi isn't hit with one huge burst. */
    private fun sendPaced(arr: Array<ByteArray>) {
        if (!pacing) { for (p in arr) send(p, dest); return }
        val perMs = max(1, (paceMbps * 1_000_000L / 8 / 1000 / (Proto.VIDEO_HDR + Proto.SHARD)).toInt())
        val start = System.nanoTime()
        for (i in arr.indices) {
            send(arr[i], dest)
            val n = i + 1
            if (n % perMs == 0 && n < arr.size) {
                val target = start + (n / perMs) * 1_000_000L
                var now = System.nanoTime()
                while (now < target) { java.util.concurrent.locks.LockSupport.parkNanos(target - now); now = System.nanoTime() }
            }
        }
    }

    private fun send(p: ByteArray, to: java.net.SocketAddress) {
        try {
            sock?.send(DatagramPacket(p, p.size, to))
            bytesSent.addAndGet(p.size.toLong())
        } catch (_: Exception) {}
    }

    // ---------- control (NACK / keyframe requests / ping) ----------

    private fun controlLoop() {
        val buf = ByteArray(4096)
        val pk = DatagramPacket(buf, buf.size)
        while (running) {
            val s = sock ?: break
            try {
                pk.length = buf.size
                s.receive(pk)
            } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
            if (!Proto.isOurs(buf, pk.length)) continue
            lastContact = SystemClock.uptimeMillis()
            val bb = ByteBuffer.wrap(buf, 0, pk.length)
            when (Proto.type(buf)) {
                Proto.T_IDR -> idrRequested.set(true)
                Proto.T_NACK -> {
                    if (pk.length < 10) continue
                    val fid = bb.getInt(4)
                    val n = bb.getShort(8).toInt() and 0xFFFF
                    val pkts = history[fid and 255] ?: continue
                    if (pkts.isEmpty() || ByteBuffer.wrap(pkts[0]).getInt(4) != fid) continue
                    if (n == Proto.NACK_ALL) {
                        for (p in pkts) send(p, dest)
                    } else {
                        var pos = 10
                        repeat(n) {
                            if (pos + 2 <= pk.length) {
                                val i = bb.getShort(pos).toInt() and 0xFFFF
                                if (i < pkts.size) send(pkts[i], dest)
                                pos += 2
                            }
                        }
                    }
                }
                Proto.T_PING -> {
                    val out = buf.copyOf(pk.length)
                    out[2] = Proto.T_PONG.toByte()
                    send(out, pk.socketAddress)
                }
            }
        }
    }

    // ---------- audio (raw PCM: no codec delay) ----------

    @SuppressLint("MissingPermission")
    private fun audioLoop(p: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29) return
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(Proto.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(Proto.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(max(minBuf, Proto.AUDIO_CHUNK * 4))
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
        rec.startRecording()
        val pkt = ByteArray(Proto.AUDIO_HDR + Proto.AUDIO_CHUNK)
        Proto.header(pkt, Proto.T_AUDIO)
        var seq = 0
        try {
            while (running) {
                val n = rec.read(pkt, Proto.AUDIO_HDR, Proto.AUDIO_CHUNK)
                if (n < 0) break
                if (n == 0) continue
                ByteBuffer.wrap(pkt).putInt(4, seq++)
                try {
                    audioSock?.send(DatagramPacket(pkt, Proto.AUDIO_HDR + n, dest))
                    bytesSent.addAndGet((Proto.AUDIO_HDR + n).toLong())
                } catch (_: Exception) {}
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
    }

    // ---------- status ----------

    private var lastBytes = 0L
    private val statusTick = object : Runnable {
        override fun run() {
            if (!running) return
            val b = bytesSent.get()
            val mbps = (b - lastBytes) * 8 / 1_000_000.0
            lastBytes = b
            val tv = if (SystemClock.uptimeMillis() - lastContact < 3000) "TV connected"
                     else "TV not answering — is Onyx Stream TV open on it?"
            val codec = if (hevc) "HEVC" else "H.264"
            status = "Streaming to $ip\n${curW}x$curH · $fps fps · $codec · %.1f Mbps · FEC $fecPct%%\n$tv".format(mbps)
            main.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacks(statusTick)
        displayListener?.let { getSystemService(DisplayManager::class.java).unregisterDisplayListener(it) }
        for (t in threads) try { t.join(700) } catch (_: Exception) {}
        if (this::dest.isInitialized) {
            val bye = ByteArray(4); Proto.header(bye, Proto.T_BYE)
            repeat(3) { send(bye, dest) }
        }
        try { vd?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        sock?.close(); sock = null
        audioSock?.close(); audioSock = null
        for (l in wifiLocks) try { l.release() } catch (_: Exception) {}
        status = "Not streaming"
        super.onDestroy()
    }
}
