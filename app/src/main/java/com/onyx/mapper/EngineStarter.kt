package com.onyx.mapper

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import rikka.shizuku.Shizuku

/** Starts the engine through Shizuku (shell rights, no Termux or PC needed). */
object EngineStarter {
    private const val REQ = 4711
    private val main = Handler(Looper.getMainLooper())
    @Volatile var busy = false; private set
    @Volatile var lastOutput = ""; private set

    fun shizukuRunning(): Boolean = try { Shizuku.pingBinder() } catch (_: Throwable) { false }

    fun granted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }

    /** Asks Shizuku for permission if needed, then starts the engine. Result arrives on the main thread. */
    fun start(ctx: Context, done: (Boolean, String) -> Unit) {
        if (!shizukuRunning()) { done(false, "Shizuku isn't running. Open Shizuku and tap Start (via Wireless debugging)."); return }
        if (!granted()) {
            val l = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != REQ) return
                    Shizuku.removeRequestPermissionResultListener(this)
                    if (grantResult == PackageManager.PERMISSION_GRANTED) run(ctx, done)
                    else done(false, "Shizuku permission was denied.")
                }
            }
            Shizuku.addRequestPermissionResultListener(l)
            Shizuku.requestPermission(REQ)
            return
        }
        run(ctx, done)
    }

    private fun run(ctx: Context, done: (Boolean, String) -> Unit) {
        if (busy) return
        busy = true
        val cmd = Store.shellStartCommand(ctx)
        Thread {
            var out: String
            var ok = false
            try {
                val m = Shizuku::class.java.getDeclaredMethod("newProcess",
                    Array<String>::class.java, Array<String>::class.java, String::class.java)
                m.isAccessible = true
                val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
                out = (p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()).trim()
                p.waitFor()
                ok = out.contains("listening on")
            } catch (t: Throwable) {
                out = "Couldn't run through Shizuku: ${t.cause ?: t}"
            }
            lastOutput = out
            busy = false
            main.post { done(ok, out) }
        }.start()
    }
}
