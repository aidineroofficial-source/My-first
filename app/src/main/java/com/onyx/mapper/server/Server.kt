package com.onyx.mapper.server

import android.os.Looper
import java.io.File
import java.io.FileWriter

/**
 * Onyx Mapper engine. Runs with ADB (shell) rights, started from Termux:
 *   app_process / com.onyx.mapper.server.Server <token>
 * Reads the controller straight from /dev/input and injects real multi-touch.
 */
object Server {
    const val PORT = 27199
    const val VERSION = 1
    private const val LOG = "/data/local/tmp/onyx_mapper.log"
    const val PROFILES = "/data/local/tmp/onyx_mapper_profiles.json"

    fun log(msg: String) {
        try { FileWriter(LOG, true).use { it.write("${System.currentTimeMillis()} $msg\n") } } catch (_: Exception) {}
    }

    @JvmStatic
    fun main(args: Array<String>) {
        System.err.println("onyx engine booting")
        val token = args.getOrNull(0) ?: ""
        try { Looper.prepareMainLooper() } catch (_: Throwable) {}
        try { File(LOG).delete() } catch (_: Exception) {}
        log("starting v$VERSION pid ${android.os.Process.myPid()}")
        try { File("/data/local/tmp/onyx_mapper.pid").writeText(android.os.Process.myPid().toString()) } catch (_: Exception) {}
        try {
            val injector = Injector()
            val engine = Engine(Touch(injector))
            engine.loadProfiles()
            val pads = PadManager(engine)
            engine.pads = pads
            val link = AppLink(engine, token)
            engine.link = link
            pads.start()
            engine.start()
            link.run() // blocks forever
        } catch (t: Throwable) {
            log("fatal: $t\n${t.stackTraceToString()}")
            System.exit(1)
        }
    }
}
