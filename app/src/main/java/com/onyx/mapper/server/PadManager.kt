package com.onyx.mapper.server

import android.os.Process
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Finds game controllers (the Vader 5 Pro over Bluetooth shows up as a normal gamepad) and reads
 * their raw events from /dev/input. In exclusive mode the device is grabbed (EVIOCGRAB) so
 * Android and the game stop seeing it — no accidental "Back" from the B button.
 */
class PadManager(private val engine: Engine) {

    class AbsInfo(val min: Int, val max: Int, val centered: Boolean)
    class Dev(val path: String, val name: String, val keys: Set<Int>, val abs: Map<Int, AbsInfo>)

    private val open = HashMap<String, FileInputStream>()
    @Volatile var names: List<String> = emptyList()
        private set
    @Volatile var centeredAxes: Set<Int> = emptySet()
        private set
    /** Android's own names for the pad's buttons/axes (from its key layout file): what A/B/X/Y really are. */
    @Volatile var keyNames: Map<Int, String> = emptyMap()
        private set
    @Volatile var axisNames: Map<Int, String> = emptyMap()
        private set
    private val layoutCache = HashMap<String, Pair<Map<Int, String>, Map<Int, String>>>()

    fun start() {
        Thread({
            while (true) {
                try { scan() } catch (t: Throwable) { Server.log("scan: $t") }
                try { Thread.sleep(2500) } catch (_: InterruptedException) {}
            }
        }, "pad-scan").start()
    }

    /** Close every reader; the scanner reopens them (used when exclusive mode is toggled). */
    fun reopen() {
        synchronized(open) { for (f in open.values) try { f.close() } catch (_: Exception) {} }
    }

    private fun scan() {
        val devs = parse(exec("getevent -p"))
        val pads = devs.filter { isPad(it) }
        names = pads.map { it.name }
        centeredAxes = pads.flatMap { d -> d.abs.filter { it.value.centered }.keys }.toSet()
        val kn = HashMap<Int, String>(); val an = HashMap<Int, String>()
        for (d in pads) {
            val (k, a) = layoutCache.getOrPut(d.path) { loadLayout(d.path) }
            kn.putAll(k); an.putAll(a)
        }
        keyNames = kn; axisNames = an
        for (d in pads) {
            val already = synchronized(open) { open.containsKey(d.path) }
            if (already) continue
            val fis = try { FileInputStream(d.path) } catch (e: Exception) { Server.log("open ${d.path}: $e"); continue }
            synchronized(open) { open[d.path] = fis }
            if (engine.grab) grab(fis.fd)
            Server.log("reading ${d.name} at ${d.path} grab=${engine.grab}")
            Thread({ read(d, fis) }, "pad-${d.path}").start()
            engine.link?.sendStatus()
        }
    }

    private fun isPad(d: Dev): Boolean {
        val n = d.name.lowercase()
        if ("vader" in n || "flydigi" in n) return true
        val hasPadButtons = d.keys.any { it in 0x130..0x13e }
        return hasPadButtons && d.abs.containsKey(0) && d.abs.containsKey(1)
    }

    private fun read(d: Dev, fis: FileInputStream) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val sz = if (Process.is64Bit()) 24 else 16
        val buf = ByteArray(sz * 64)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        try {
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                var off = 0
                while (off + sz <= n) {
                    val type = bb.getShort(off + sz - 8).toInt() and 0xFFFF
                    val code = bb.getShort(off + sz - 6).toInt() and 0xFFFF
                    val value = bb.getInt(off + sz - 4)
                    when (type) {
                        1 -> if (value != 2) engine.onKey(code, value != 0)
                        3 -> engine.onAbs(code, normalize(d.abs[code], value))
                        0 -> engine.onSync()
                    }
                    off += sz
                }
            }
        } catch (_: Exception) {
        } finally {
            synchronized(open) { open.remove(d.path) }
            try { fis.close() } catch (_: Exception) {}
            engine.padGone()
            engine.link?.sendStatus()
        }
    }

    private fun normalize(a: AbsInfo?, v: Int): Float {
        if (a == null || a.max == a.min) return v.toFloat()
        return if (a.centered) {
            val mid = (a.min + a.max) / 2f
            val half = (a.max - a.min) / 2f
            ((v - mid) / half).coerceIn(-1f, 1f)
        } else {
            ((v - a.min).toFloat() / (a.max - a.min)).coerceIn(0f, 1f)
        }
    }

    private fun grab(fd: FileDescriptor) {
        val EVIOCGRAB = 0x40044590
        try {
            val os = Class.forName("android.system.Os")
            os.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.javaPrimitiveType).invoke(null, fd, EVIOCGRAB)
            return
        } catch (_: Throwable) {}
        try {
            val libcore = Class.forName("libcore.io.Libcore").getField("os").get(null)!!
            val refCls = Class.forName("android.system.Int32Ref")
            val ref = refCls.getConstructor(Int::class.javaPrimitiveType).newInstance(1)
            libcore.javaClass.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.javaPrimitiveType, refCls)
                .invoke(libcore, fd, EVIOCGRAB, ref)
        } catch (t: Throwable) { Server.log("grab failed: $t") }
    }

    private fun sysHex(path: String): Int =
        try { java.io.File(path).readText().trim().toInt(16) } catch (_: Exception) { -1 }

    /** Finds the .kl file Android uses for this exact controller (vendor/product), like the input system does. */
    private fun loadLayout(devPath: String): Pair<Map<Int, String>, Map<Int, String>> {
        val ev = devPath.substringAfterLast('/')
        val base = "/sys/class/input/$ev/device/id"
        val v = sysHex("$base/vendor"); val p = sysHex("$base/product"); val ver = sysHex("$base/version")
        val dirs = listOf("/odm/usr/keylayout", "/vendor/usr/keylayout", "/system/usr/keylayout",
            "/product/usr/keylayout", "/data/system/devices/keylayout")
        val names = ArrayList<String>()
        if (v >= 0 && p >= 0) {
            if (ver >= 0) names.add("Vendor_%04x_Product_%04x_Version_%04x.kl".format(v, p, ver))
            names.add("Vendor_%04x_Product_%04x.kl".format(v, p))
        }
        names.add("Generic.kl")
        for (n in names) for (dir in dirs) {
            val f = java.io.File(dir, n)
            if (f.canRead()) {
                Server.log("layout for $ev (${"%04x:%04x".format(v, p)}): ${f.path}")
                return parseKl(f.readText())
            }
        }
        return emptyMap<Int, String>() to emptyMap()
    }

    private fun num(t: String): Int? = if (t.startsWith("0x")) t.substring(2).toIntOrNull(16) else t.toIntOrNull()

    private fun parseKl(text: String): Pair<Map<Int, String>, Map<Int, String>> {
        val keys = HashMap<Int, String>(); val axes = HashMap<Int, String>()
        for (raw in text.lines()) {
            val t = raw.substringBefore('#').trim().split(Regex("\\s+"))
            if (t.size < 3) continue
            if (t[0] == "key" && t[1] != "usage") num(t[1])?.let { keys[it] = t[2] }
            else if (t[0] == "axis") {
                val c = num(t[1]) ?: continue
                when (t[2]) {
                    "invert" -> if (t.size >= 4) axes[c] = t[3]
                    "split" -> {}
                    else -> axes[c] = t[2]
                }
            }
        }
        return keys to axes
    }

    private fun exec(cmd: String): String = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(); out
    } catch (_: Exception) { "" }

    private fun parse(out: String): List<Dev> {
        val res = ArrayList<Dev>()
        var path: String? = null
        var name = ""
        var keys = HashSet<Int>()
        var abs = HashMap<Int, AbsInfo>()
        var section = ""
        val absRe = Regex("([0-9a-f]{4})\\s*:\\s*value (-?\\d+), min (-?\\d+), max (-?\\d+)")
        fun flush() { path?.let { res.add(Dev(it, name, keys, abs)) } }
        for (raw in out.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("add device") -> {
                    flush()
                    path = line.substringAfter(": ").trim()
                    name = ""; keys = HashSet(); abs = HashMap(); section = ""
                }
                line.startsWith("name:") -> name = line.substringAfter("\"").substringBeforeLast("\"")
                line.startsWith("KEY (0001):") -> { section = "KEY"; parseKeys(line.substringAfter("):"), keys) }
                line.startsWith("ABS (0003):") -> { section = "ABS"; parseAbs(line.substringAfter("):"), absRe, abs) }
                Regex("^[A-Z]+ \\([0-9a-f]{4}\\):").containsMatchIn(line) || line.startsWith("input props") || line.startsWith("events:") -> section = ""
                section == "KEY" -> parseKeys(line, keys)
                section == "ABS" -> parseAbs(line, absRe, abs)
            }
        }
        flush()
        return res
    }

    private fun parseKeys(s: String, into: MutableSet<Int>) {
        for (t in s.trim().split(Regex("\\s+"))) t.toIntOrNull(16)?.let { into.add(it) }
    }

    private fun parseAbs(s: String, re: Regex, into: MutableMap<Int, AbsInfo>) {
        val m = re.find(s) ?: return
        val code = m.groupValues[1].toInt(16)
        val value = m.groupValues[2].toInt()
        val min = m.groupValues[3].toInt()
        val max = m.groupValues[4].toInt()
        val mid = (min + max) / 2.0
        val centered = Math.abs(value - mid) <= (max - min) * 0.25
        into[code] = AbsInfo(min, max, centered)
    }
}
