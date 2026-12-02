package com.qcenaman.nassaver.service

import android.content.Context
import com.qcenaman.nassaver.core.LogStore
import com.qcenaman.nassaver.core.net.ConnectProxy
import com.qcenaman.nassaver.core.net.TunnelState
import java.io.File
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * The public address for share links: runs the bundled Tailscale Funnel helper (libtsfunnel.so), a Tailscale
 * machine of its own, pointed at the share-only listener, and restarts it with backoff.
 */
object PublicTunnel {
    const val HOSTNAME = "nassaver"
    private const val BINARY = "libtsfunnel.so"

    @Volatile var state = TunnelState()
        private set
    private var started = false
    private val proxy by lazy {
        val password = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        ConnectProxy("nas", password) {}
    }

    /** The public "https://…" address while the tunnel is up, else null. */
    fun url(): String? = state.takeIf { it.status == "up" }?.url?.ifEmpty { null }

    @Synchronized
    fun start(ctx: Context, port: Int) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        thread(name = "tunnel", isDaemon = true) { loop(app, port, Logs.get(app)) }
    }

    private fun loop(ctx: Context, port: Int, log: LogStore) {
        val bin = File(ctx.applicationInfo.nativeLibraryDir, BINARY)
        if (!bin.exists()) {
            state = TunnelState("error", error = "helper missing from this build")
            log.add("public address: helper missing from this build")
            return
        }
        var backoff = 1_000L
        while (true) {
            val startedAt = System.currentTimeMillis()
            var lastErr = ""
            try {
                killStale()
                proxy.start()
                val dir = File(ctx.filesDir, "tsnet").apply { mkdirs() }
                val pb = ProcessBuilder(bin.path, "-dir", dir.path, "-hostname", HOSTNAME, "-target", "127.0.0.1:$port")
                pb.environment().apply {
                    put("HOME", dir.path); put("TMPDIR", ctx.cacheDir.path)
                    put("HTTPS_PROXY", proxy.url()); put("HTTP_PROXY", proxy.url()); put("NO_PROXY", "127.0.0.1,localhost")
                }
                val p = pb.start()
                state = state.copy(status = "starting", error = "")
                thread(isDaemon = true, name = "tunnel-err") {
                    runCatching { p.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) lastErr = it.take(300) } }
                }
                p.inputStream.bufferedReader().forEachLine { onLine(log, it) }
                val code = p.waitFor()
                log.add("public address: helper stopped ($code)" + if (lastErr.isNotEmpty()) ": $lastErr" else "")
            } catch (e: Exception) {
                lastErr = "${e.javaClass.simpleName}: ${e.message}"
                log.add("public address: helper failed: $lastErr")
            }
            backoff = TunnelState.nextBackoff(backoff, System.currentTimeMillis() - startedAt)
            state = state.copy(status = "restarting in ${backoff / 1000}s", url = "", error = state.error.ifEmpty { lastErr })
            try { Thread.sleep(backoff) } catch (_: InterruptedException) { return }
        }
    }

    private fun onLine(log: LogStore, line: String) {
        val before = state
        val now = before.after(line)
        state = now
        if (now.login.isNotEmpty() && now.login != before.login) log.add("public address: Tailscale sign-in needed: ${now.login}")
        if (now.status == "up" && before.status != "up") log.add("public address up: ${now.url}")
        if (now.error.isNotEmpty() && now.error != before.error) log.add("public address: ${now.error}")
    }

    /** A helper left over from an earlier run of the app would hold the Tailscale machine; only our own processes are visible here. */
    private fun killStale() {
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == android.os.Process.myPid()) return@forEach
            val cmd = runCatching { File(d, "cmdline").readText() }.getOrDefault("")
            if (cmd.contains(BINARY)) android.os.Process.killProcess(pid)
        }
    }
}
