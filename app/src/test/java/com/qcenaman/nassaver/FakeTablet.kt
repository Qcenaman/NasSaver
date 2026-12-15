package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.auth.Auth
import com.qcenaman.nassaver.core.http.Http
import com.qcenaman.nassaver.core.http.HttpServer
import com.qcenaman.nassaver.core.http.Request
import com.qcenaman.nassaver.core.http.Response
import com.qcenaman.nassaver.core.share.FolderLogins

/**
 * CodeRoom's (or WhatsLocal's) "/nas/" API as the handoff describes it, over in-memory folders, for testing folder
 * logins. A file named "a/b.txt" is in subfolder "a"; "a/" (or "") lists a folder.
 */
class FakeTablet(private val key: String) : AutoCloseable {
    inner class Person(val id: String, var name: String, password: String, val label: String, val quota: Long) {
        var epoch = 1L
        private var salt = ByteArray(16) { it.toByte() }
        var hash: ByteArray = Auth.hash(password, salt, ITER)
        val files = LinkedHashMap<String, ByteArray>()

        /** What "@claude resetlogin" does: new name and password, everyone logged out. */
        fun reset(newName: String, password: String) {
            name = newName
            salt = ByteArray(16) { (it + 7).toByte() }
            hash = Auth.hash(password, salt, ITER)
            epoch++
        }

        fun json() = "{\"id\":\"$id\",\"name\":${str(name)},\"iter\":$ITER,\"salt\":\"${hex(salt)}\",\"hash\":\"${hex(hash)}\"," +
            "\"epoch\":$epoch,\"label\":${str(label)},\"quota\":$quota}"
    }

    val people = mutableListOf<Person>()
    @Volatile var badSignatures = 0
    private val server = HttpServer(0, ::handle, host = "127.0.0.1").also { check(it.start()) }
    val url get() = "http://127.0.0.1:" + server.boundPort
    private var stopped = false

    fun add(id: String, name: String, password: String, label: String, quota: Long) = Person(id, name, password, label, quota).also { people += it }

    override fun close() {
        if (!stopped) server.stop()
        stopped = true
    }

    private fun handle(req: Request): Response {
        // The request target as NasSaver sent it: its path is encoded with Http.encodePath, then "?epoch=".
        val target = Http.encodePath(req.path) + (req.query["epoch"]?.let { "?epoch=$it" } ?: "")
        val time = req.header("x-nas-time").orEmpty()
        if (req.header("x-nas-sig") != FolderLogins.hmacHex(key, req.method + "\n" + target + "\n" + time)) {
            badSignatures++
            return Response.json(401, "{\"error\":\"signature\"}")
        }
        if (req.path == "/nas/users") return Response.json(200, "{\"users\":[" + people.joinToString(",") { it.json() } + "]}")
        val m = Regex("^/nas/f/([0-9a-f]{32})/(.*)$").find(req.path) ?: return Response.json(404, "{}")
        val p = people.firstOrNull { it.id == m.groupValues[1] } ?: return Response.json(404, "{}")
        if (req.query["epoch"] != p.epoch.toString()) return Response.json(409, "{\"error\":\"epoch\"}")
        val name = m.groupValues[2]
        return when {
            name.isEmpty() || name.endsWith("/") -> Response.json(200, listing(p, name))
            req.method == "GET" -> p.files[name]?.let { file(req, it) } ?: Response.json(404, "{}")
            req.method == "PUT" -> put(req, p, name)
            req.method == "DELETE" -> if (p.files.remove(name) != null) Response.empty(204) else Response.json(404, "{}")
            else -> Response.json(405, "{}")
        }
    }

    private fun put(req: Request, p: Person, name: String): Response {
        val body = req.acceptBody().readBytes()
        if (p.files.values.sumOf { it.size } + body.size > p.quota) return Response.json(413, "{\"error\":\"Your folder is full (${p.quota} B).\"}")
        p.files[name] = body
        return Response.json(201, "{\"name\":${str(name)}}")
    }

    private fun listing(p: Person, dir: String): String {
        val inside = p.files.entries.withIndex().filter { it.value.key.startsWith(dir) }
        val files = inside.filter { !it.value.key.removePrefix(dir).contains('/') }
            .joinToString(",") { (i, e) -> "{\"name\":${str(e.key.removePrefix(dir))},\"size\":${e.value.size},\"mtime\":${1_700_000_000_000L + i}}" }
        val dirs = inside.map { it.value.key.removePrefix(dir) }.filter { it.contains('/') }.map { it.substringBefore('/') }.distinct()
            .joinToString(",") { "{\"name\":${str(it)},\"mtime\":1700000000000}" }
        return "{\"label\":${str(p.label)},\"used\":${p.files.values.sumOf { it.size }},\"quota\":${p.quota},\"files\":[$files],\"dirs\":[$dirs]}"
    }

    private fun file(req: Request, data: ByteArray): Response {
        val r = Regex("^bytes=(\\d+)-(\\d+)$").find(req.header("range").orEmpty())
            ?: return Response(200, Response.Body.Bytes(data)).header("ETag", "\"e${data.size}\"")
        val a = r.groupValues[1].toInt()
        val b = minOf(r.groupValues[2].toInt(), data.size - 1)
        return Response(206, Response.Body.Bytes(data.copyOfRange(a, b + 1)))
            .header("Content-Range", "bytes $a-$b/${data.size}").header("ETag", "\"e${data.size}\"")
    }

    companion object {
        const val ITER = 10_000

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        fun str(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}
