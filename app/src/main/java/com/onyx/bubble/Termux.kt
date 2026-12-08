package com.onyx.bubble

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to Termux quietly: installs and starts the bridge, and sends questions to it. */
object Termux {
    const val PKG = "com.termux"
    private const val BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val HOME = "/data/data/com.termux/files/home"
    private const val BRIDGE = "http://127.0.0.1:8765"

    /** The one command the user pastes into Termux once. Ends by opening Claude Code to log in. */
    const val SETUP_COMMAND =
        "yes | pkg upgrade -y && pkg install -y nodejs proot-distro && " +
        "(proot-distro list 2>/dev/null | grep -q 'ubuntu.*installed' || proot-distro install ubuntu || true) && " +
        "proot-distro login ubuntu -- bash -c 'apt-get update && apt-get install -y curl ca-certificates && curl -fsSL https://claude.ai/install.sh | bash' && " +
        "mkdir -p ~/.termux && touch ~/.termux/termux.properties && " +
        "sed -i 's/^# *allow-external-apps.*/allow-external-apps = true/' ~/.termux/termux.properties && " +
        "(grep -q '^allow-external-apps' ~/.termux/termux.properties || echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && " +
        "termux-reload-settings && echo 'Setup done. Log in to Claude now:' && proot-distro login ubuntu -- /root/.local/bin/claude"

    const val LOGIN_COMMAND = "proot-distro login ubuntu -- /root/.local/bin/claude"

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0); true
    } catch (e: PackageManager.NameNotFoundException) { false }

    /** Runs a bash script inside Termux in the background (no Termux window). */
    fun run(ctx: Context, script: String) {
        val i = Intent().apply {
            setClassName(PKG, "com.termux.app.RunCommandService")
            action = "com.termux.RUN_COMMAND"
            putExtra("com.termux.RUN_COMMAND_PATH", BASH)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        }
        try { ctx.startForegroundService(i) } catch (e: Exception) { ctx.startService(i) }
    }

    /** Copies the bridge into Termux and starts it if it isn't already running. */
    fun startBridge(ctx: Context) {
        val js = ctx.assets.open("bridge.js").readBytes()
        val b64 = Base64.encodeToString(js, Base64.NO_WRAP)
        val script = """
            mkdir -p ~/onyx-bubble
            echo '$b64' | base64 -d > ~/onyx-bubble/bridge.js
            termux-wake-lock 2>/dev/null
            if ! pgrep -f 'onyx-bubble/bridge.js' >/dev/null; then
              nohup node ~/onyx-bubble/bridge.js > ~/onyx-bubble/bridge.log 2>&1 &
            fi
        """.trimIndent()
        run(ctx, script)
    }

    fun ping(): Boolean = try {
        val c = URL("$BRIDGE/ping").openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 1500
        val ok = c.responseCode == 200
        c.disconnect(); ok
    } catch (e: Exception) { false }

    data class Answer(val ok: Boolean, val text: String, val session: String?, val needsLogin: Boolean)

    fun ask(question: String, jpeg: ByteArray?, session: String?): Answer = try {
        val body = JSONObject().apply {
            put("question", question)
            if (jpeg != null) put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP))
            if (session != null) put("session", session)
        }.toString().toByteArray()
        val c = URL("$BRIDGE/ask").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 3000; c.readTimeout = 130000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body) }
        val txt = (if (c.responseCode < 400) c.inputStream else c.errorStream).bufferedReader().readText()
        c.disconnect()
        val j = JSONObject(txt)
        if (j.optBoolean("ok")) Answer(true, j.optString("answer"), j.optString("session").ifEmpty { null }, false)
        else Answer(false, j.optString("error", "Something went wrong"), null, j.optBoolean("needsLogin"))
    } catch (e: Exception) {
        Answer(false, "Can't reach Claude in Termux. Open Onyx Bubble and tap Start again.", null, false)
    }
}
