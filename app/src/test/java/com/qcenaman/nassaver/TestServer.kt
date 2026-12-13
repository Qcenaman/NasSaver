package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.PcWaker
import com.qcenaman.nassaver.core.Router
import com.qcenaman.nassaver.core.api.Api
import com.qcenaman.nassaver.core.auth.Auth
import com.qcenaman.nassaver.core.dav.WebDav
import com.qcenaman.nassaver.core.fs.Drive
import com.qcenaman.nassaver.core.fs.DriveNames
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.http.HttpServer
import com.qcenaman.nassaver.core.share.FolderLogins
import com.qcenaman.nassaver.core.share.Shares
import com.qcenaman.nassaver.core.share.Spaces
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.util.Base64

/** A real server on a free port over two temp "drives", plus a raw-socket client. */
class TestServer(root: File, withLogin: Boolean = true) : AutoCloseable {
    val driveA = File(root, "a").apply { mkdirs() }
    val driveB = File(root, "b").apply { mkdirs() }
    val logLines = mutableListOf<String>()
    private val store = object : Auth.Store {
        var saved: Auth.Login? = null
        override fun load() = saved
        override fun save(login: Auth.Login?) { saved = login }
    }
    val auth = Auth(store, iterations = 1000).also { if (withLogin) it.setLogin(USER, PASS) }
    val packets = mutableListOf<ByteArray>()
    private val macStore = object : PcWaker.Store {
        var mac: String? = null
        override fun load() = mac
        override fun save(mac: String) { this.mac = mac }
    }
    private val nameStore = object : DriveNames.Store {
        var names: Map<String, String> = emptyMap()
        override fun load() = names
        override fun save(names: Map<String, String>) { this.names = names }
    }
    private val driveNames = DriveNames({ listOf(Drive("Drive A", driveA), Drive("Drive B", driveB)) }, nameStore)
    private val fs = VirtualFs(driveNames, cacheMs = 0)
    val shareStore = MemoryShares()
    /** The clock share links go by; move it forward to make links expire. */
    @Volatile var clock = 1_000_000L
    val notesStore = MemoryShares()
    // The player script comes from the app's web folder, as on the TV.
    private val shares = Shares(fs, shareStore, now = { clock }, notesStore = notesStore, asset = { File("src/main/assets/web/$it").takeIf(File::isFile)?.readBytes() })
    val spaces = Spaces(fs, MemoryShares(), now = { clock })
    /** Folder logins; point them at a fake tablet with setUrl. */
    val logins = FolderLogins(MemoryShares(), now = { clock }, log = { synchronized(logLines) { logLines += it } })
    private val router = Router(
        auth, WebDav(fs, log = { synchronized(logLines) { logLines += it } }, moved = shares.notes::moved), Api(fs, PcWaker(macStore) { packets += it; 1 }, driveNames, shares),
        page = { "<html>ui</html>".toByteArray() }, status = { "<html>status</html>" },
        shares = shares,
        spaces = spaces,
        folderLogins = logins,
    )
    private val server = HttpServer(0, router::handle).also { check(it.start()) }
    private val publicServer = HttpServer(0, router::handlePublic, host = "127.0.0.1").also { check(it.start()) }
    val port get() = server.boundPort
    /** The share-only listener. */
    val publicPort get() = publicServer.boundPort

    override fun close() {
        server.stop()
        publicServer.stop()
    }

    data class Resp(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text get() = body.decodeToString()
        fun header(name: String) = headers[name.lowercase()]
    }

    fun req(
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        login: Boolean = true,
        port: Int = this.port,
    ): Resp = Socket("127.0.0.1", port).use { s ->
        val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: tv\r\nConnection: close\r\n")
        if (login) sb.append("Authorization: ").append(basic(USER, PASS)).append("\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        if (body != null) sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("\r\n")
        s.getOutputStream().write(sb.toString().toByteArray())
        body?.let { s.getOutputStream().write(it) }
        parse(s.getInputStream().readBytes())
    }

    class MemoryShares : Shares.Store {
        @Volatile var saved: Map<String, String> = emptyMap()
        override fun load() = saved
        override fun save(shares: Map<String, String>) { saved = shares }
    }

    companion object {
        const val USER = "tv"
        const val PASS = "secret1"

        fun basic(user: String, pass: String) = "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray())

        fun parse(raw: ByteArray): Resp {
            val text = String(raw, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            val head = text.substring(0, split).split("\r\n")
            val headers = head.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            return Resp(head[0].split(' ')[1].toInt(), headers, raw.copyOfRange(split + 4, raw.size))
        }

        /** Reads one response with a Content-Length from a kept-alive connection. */
        fun readOne(input: InputStream): Resp {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val b = input.read()
                check(b >= 0) { "connection closed" }
                head.append(b.toChar())
            }
            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            val body = ByteArray(length)
            var off = 0
            while (off < length) off += input.read(body, off, length - off).also { check(it > 0) }
            return parse((head.toString().toByteArray(Charsets.ISO_8859_1)) + body)
        }
    }
}
