package com.onyx.mapper.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Talks to the Onyx Mapper app over localhost (token-protected so no other app can drive it). */
class AppLink(private val engine: Engine, private val token: String) {
    @Volatile private var out: BufferedWriter? = null
    @Volatile private var sock: Socket? = null
    @Volatile var watch = false

    fun run() {
        val ss = ServerSocket(Server.PORT, 4, InetAddress.getByName("127.0.0.1"))
        Server.log("listening on ${Server.PORT}")
        while (true) {
            val s = ss.accept()
            Thread({ handle(s) }, "link").start()
        }
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            val reader = s.getInputStream().bufferedReader()
            val first = JSONObject(reader.readLine() ?: return)
            if (token.isNotEmpty() && first.optString("auth") != token) { s.close(); return }
            try { sock?.close() } catch (_: Exception) {}
            sock = s
            out = BufferedWriter(OutputStreamWriter(s.getOutputStream()))
            sendStatus()
            while (true) {
                val line = reader.readLine() ?: break
                val m = try { JSONObject(line) } catch (_: Exception) { continue }
                when (m.optString("type")) {
                    "profiles" -> engine.setProfiles(m.optJSONObject("data") ?: JSONObject())
                    "enable" -> engine.changeEnabled(m.optBoolean("on", true))
                    "learn" -> engine.learn = m.optBoolean("on", false)
                    "watch" -> watch = m.optBoolean("on", false)
                    "grab" -> engine.changeGrab(m.optBoolean("on", true))
                    "stop" -> { engine.touch.releaseAll(); System.exit(0) }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (sock === s) {
                out = null; watch = false; engine.learn = false
                if (!engine.enabled) engine.changeEnabled(true) // never leave mapping off if the editor died
            }
            try { s.close() } catch (_: Exception) {}
        }
    }

    fun send(o: JSONObject) {
        val w = out ?: return
        synchronized(this) {
            try { w.write(o.toString()); w.newLine(); w.flush() } catch (_: Exception) { out = null }
        }
    }

    fun sendStatus() {
        val pads = JSONArray(); engine.pads?.names?.forEach { pads.put(it) }
        val cen = JSONArray(); engine.pads?.centeredAxes?.forEach { cen.put(it) }
        val kn = JSONObject(); engine.pads?.keyNames?.forEach { (c, n) -> kn.put(c.toString(), n) }
        val an = JSONObject(); engine.pads?.axisNames?.forEach { (c, n) -> an.put(c.toString(), n) }
        send(JSONObject().put("type", "status").put("v", Server.VERSION).put("pads", pads)
            .put("fg", engine.fgPkg).put("grab", engine.grab).put("centered", cen).put("kn", kn).put("an", an)
            .put("w", engine.screenW.toDouble()).put("h", engine.screenH.toDouble()))
    }

    fun sendRaw(id: String) = send(JSONObject().put("type", "raw").put("id", id))
    fun sendState(o: JSONObject) = send(o)
}
