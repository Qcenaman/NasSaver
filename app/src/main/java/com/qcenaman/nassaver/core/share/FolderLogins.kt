package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.auth.Auth
import com.qcenaman.nassaver.core.fs.Mime
import com.qcenaman.nassaver.core.http.Http
import com.qcenaman.nassaver.core.http.MiniJson
import com.qcenaman.nassaver.core.http.Request
import com.qcenaman.nassaver.core.http.Response
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Folder logins: each person with a private folder on the tablet (WhatsApp Claude and CodeRoom) or on the laptop
 * (WhatsLocal and QwenRoom) gets a permanent link "/u/<id>/" here. It asks for the name and password they chose in
 * WhatsApp, then shows their folder, and only that, read live from that device through its signed "/nas/" API (each
 * device has its own key). The devices keep the logins (PBKDF2 hashes); a copy is kept here so passwords are checked
 * here too. Laptop folders can have subfolders: "/u/<id>/a/b/" lists one.
 */
class FolderLogins(
    private val store: Shares.Store,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    /** A PBKDF2-HMAC-SHA256 password hash: [salt] and [hash] in hex. */
    class Secret(val iter: Int, val salt: String, val hash: String)

    class User(val id: String, val name: String, val secret: Secret, val epoch: Long, val label: String, val source: Source = Source.TABLET)

    /** Where folders live: [prefix] of its settings, and the WhatsApp word that resets a login there. */
    enum class Source(val prefix: String, val trigger: String) {
        TABLET("", "@claude"),
        LAPTOP("laptop.", "@local"),
    }

    /** What [ShareProvider] reports: the tablet's address, the shared key, how many logins came over and when. */
    class Status(val url: String, val key: String, val users: Int, val synced: Long, val error: String)

    private val random = SecureRandom()
    private var settings: MutableMap<String, String>? = null
    @Volatile private var users: Map<String, User> = emptyMap()
    private val bySource = java.util.concurrent.ConcurrentHashMap<Source, Map<String, User>>()
    private val pulledAt = java.util.concurrent.ConcurrentHashMap<Source, Long>()
    private val pullLock = Any()
    private val failures = HashMap<String, MutableList<Long>>()

    // ---- settings and the logins from the tablet ----------------------------------------------------------

    @Synchronized
    private fun settings(): MutableMap<String, String> = settings ?: HashMap(store.load()).also { m ->
        var changed = false
        for (k in listOf("secret") + Source.entries.map { it.prefix + "key" }) if (m[k].isNullOrEmpty()) { m[k] = hex(KEY_BYTES); changed = true }
        if (changed) store.save(m)
        for (src in Source.entries) bySource[src] = parseUsers(m[src.prefix + "users"].orEmpty(), src)
        merge()
        settings = m
    }

    @Synchronized
    private fun merge() {
        users = Source.entries.flatMap { bySource[it].orEmpty().values }.associateBy { it.id }
    }

    @Synchronized
    private fun update(change: (MutableMap<String, String>) -> Unit) {
        val m = settings()
        change(m)
        store.save(m)
    }

    fun status(source: Source = Source.TABLET): Status {
        pull(0L, source)
        val m = settings()
        val p = source.prefix
        return Status(m[p + "url"].orEmpty(), m[p + "key"].orEmpty(), bySource[source].orEmpty().size, m[p + "synced"]?.toLongOrNull() ?: 0L, m[p + "error"].orEmpty())
    }

    /** Sets where a device's API is ("https://…", no path after it), then fetches the logins; null when [url] is no address. */
    fun setUrl(url: String, source: Source = Source.TABLET): Status? {
        val u = url.trim().trimEnd('/')
        if (!Regex("^https?://[A-Za-z0-9.-]+(:\\d{1,5})?$").matches(u)) return null
        update { it[source.prefix + "url"] = u }
        return status(source)
    }

    /** Fetches the logins from one device, unless the last try was less than [minAge] ms ago. */
    private fun pull(minAge: Long, source: Source) = synchronized(pullLock) {
        val t = now()
        val p = source.prefix
        if (settings()[p + "url"].isNullOrEmpty() || t - (pulledAt[source] ?: 0L) < minAge) return@synchronized
        pulledAt[source] = t
        try {
            val c = open(source, "GET", "/nas/users")
            try {
                val code = c.responseCode
                if (code != 200) throw IOException("the folders' device answered HTTP $code")
                val body = read(c.inputStream, USERS_MAX)
                bySource[source] = parseUsers(body, source, strict = true)
                merge()
                update { it[p + "users"] = body; it[p + "synced"] = t.toString(); it.remove(p + "error") }
            } finally {
                c.disconnect()
            }
        } catch (e: IOException) {
            update { it[p + "error"] = e.message ?: e.javaClass.simpleName }
        } catch (e: MiniJson.BadJson) {
            update { it[p + "error"] = "the device's list of logins is not valid JSON: " + e.message }
        }
    }

    private fun parseUsers(json: String, source: Source, strict: Boolean = false): Map<String, User> {
        if (json.isEmpty()) return emptyMap()
        val root = try {
            MiniJson.parse(json) as? Map<*, *>
        } catch (e: MiniJson.BadJson) {
            if (strict) throw e
            null
        }
        val list = root?.get("users") as? List<*> ?: if (strict) throw MiniJson.BadJson("no users list") else return emptyMap()
        return list.mapNotNull { (it as? Map<*, *>)?.let { m -> userOf(m, source) } }.associateBy { it.id }
    }

    private fun userOf(m: Map<*, *>, source: Source): User? {
        val id = (m["id"] as? String)?.takeIf { ID.matches(it) } ?: return null
        val iter = (m["iter"] as? Number)?.toLong()?.takeIf { it in MIN_ITER..MAX_ITER } ?: return null
        val salt = (m["salt"] as? String)?.takeIf { HEX.matches(it) } ?: return null
        val hash = (m["hash"] as? String)?.takeIf { it.length == HASH_HEX && HEX.matches(it) } ?: return null
        val name = (m["name"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        return User(id, name, Secret(iter.toInt(), salt, hash), (m["epoch"] as? Number)?.toLong() ?: 0L, (m["label"] as? String).orEmpty(), source)
    }

    private fun user(id: String): User? {
        users[id]?.let { known ->
            pull(FRESH_MS, known.source)
            users[id]?.let { return it }
        }
        for (src in Source.entries) pull(MIN_PULL_MS, src)
        return users[id]
    }

    // ---- the signed API on the tablet ----------------------------------------------------------------------

    private fun open(source: Source, method: String, target: String): HttpURLConnection {
        val m = settings()
        val url = URL(m[source.prefix + "url"].orEmpty() + target)
        val time = now().toString()
        return connect(url).apply {
            requestMethod = method
            connectTimeout = CONNECT_MS
            readTimeout = READ_MS
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("X-Nas-Time", time)
            setRequestProperty("X-Nas-Sig", hmacHex(m[source.prefix + "key"].orEmpty(), method + "\n" + url.file + "\n" + time))
        }
    }

    private fun target(u: User, name: String = "") = "/nas/f/" + u.id + "/" + Http.encodePath(name) + "?epoch=" + u.epoch

    // ---- the public route ----------------------------------------------------------------------------------

    /** [rest] follows "/u/"; [client] is the visitor's address; [secure] = reached over HTTPS (the login cookie says so). */
    fun serve(req: Request, rest: String, client: String, secure: Boolean): Response {
        val id = rest.substringBefore('/')
        val u = (if (ID.matches(id)) user(id) else null) ?: return notFound()
        if (!rest.contains('/')) return Response.redirect(PREFIX + id + "/").header("Cache-Control", "no-store")
        val name = rest.substringAfter('/')
        if (name.isEmpty()) return home(req, u, client, secure)
        if (!loggedIn(req, u)) {
            if (name.endsWith("/") && req.method == "GET") return Response(303).header("Location", PREFIX + u.id + "/").header("Cache-Control", "no-store")
            return Response.text(401, "Log in first: reload the page.\n").header("Cache-Control", "no-store")
        }
        if (name.endsWith("/")) {
            if (!validPath(name.dropLast(1))) return Response.text(400, "bad folder name\n")
            if (req.method != "GET" && req.method != "HEAD") return Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD")
            return try {
                folder(u, secure, name)
            } catch (e: IOException) {
                offline(e)
            }
        }
        if (!validPath(name)) return Response.text(400, "bad file name\n")
        return try {
            when (req.method) {
                "GET", "HEAD" -> download(req, u, name)
                "PUT" -> upload(req, u, name, client)
                "DELETE" -> remove(u, name, client)
                else -> Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD, PUT, DELETE")
            }
        } catch (e: IOException) {
            offline(e)
        }
    }

    private fun home(req: Request, u: User, client: String, secure: Boolean): Response = when {
        req.method == "POST" && req.query.containsKey("login") -> login(req, u, client, secure)
        req.method == "POST" && req.query.containsKey("logout") ->
            Response(303).header("Location", PREFIX + u.id + "/").header("Set-Cookie", cookie(u, "", 0, secure)).header("Cache-Control", "no-store")
        req.method != "GET" && req.method != "HEAD" -> Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD, POST")
        !loggedIn(req, u) -> loginPage(200, "", u.source)
        else -> try {
            folder(u, secure)
        } catch (e: IOException) {
            offline(e)
        }
    }

    private fun login(req: Request, u: User, client: String, secure: Boolean): Response {
        val key = u.id + "|" + client
        if (locked(key) || locked(client)) return loginPage(429, "Too many tries. Wait 15 minutes, then try again.", u.source)
        val form = Http.parseQuery(req.bodyText(FORM_MAX))
        val name = form["name"].orEmpty().trim()
        val password = form["password"].orEmpty()
        var who = u
        var ok = matches(who, name, password)
        if (!ok) {
            // Maybe the login was just changed in WhatsApp: fetch it again and try once more.
            pull(MIN_PULL_MS, u.source)
            users[u.id]?.takeIf { it.secret.hash != u.secret.hash || !it.name.equals(u.name, ignoreCase = true) }?.let {
                who = it
                ok = matches(it, name, password)
            }
        }
        if (!ok) {
            failed(key)
            failed(client)
            log("folder login: wrong name or password for " + u.label + "'s folder from " + client)
            return loginPage(401, "Wrong name or password.", u.source)
        }
        synchronized(failures) { failures.remove(key) }
        log("folder login: " + who.label + "'s folder opened from " + client)
        val expires = now() + SESSION_MS
        return Response(303).header("Location", PREFIX + who.id + "/")
            .header("Set-Cookie", cookie(who, session(who, expires), SESSION_MS / 1000, secure))
            .header("Cache-Control", "no-store")
    }

    private fun matches(u: User, name: String, password: String): Boolean {
        // The hash runs even for a wrong name, so a wrong name takes as long as a wrong password.
        val good = MessageDigest.isEqual(Auth.hash(password, unhex(u.secret.salt), u.secret.iter), unhex(u.secret.hash))
        return good && u.name.equals(name, ignoreCase = true)
    }

    private fun folder(u: User, secure: Boolean, sub: String = ""): Response {
        val c = open(u.source, "GET", target(u, sub))
        try {
            val code = c.responseCode
            if (code == 409) return loggedOut(u, secure)
            if (code == 404) return notFound()
            if (code != 200) return Response.text(502, "Your folder's device answered with an error ($code). Try again later.\n")
            val m = MiniJson.parse(read(c.inputStream, LIST_MAX)) as? Map<*, *> ?: throw IOException("bad folder list")
            val files = (m["files"] as? List<*>).orEmpty().mapNotNull { f ->
                val e = f as? Map<*, *> ?: return@mapNotNull null
                val n = (e["name"] as? String)?.takeIf(Spaces::validName) ?: return@mapNotNull null
                FolderPage.Entry(n, (e["size"] as? Number)?.toLong() ?: 0L, (e["mtime"] as? Number)?.toLong() ?: 0L)
            }
            val dirs = (m["dirs"] as? List<*>).orEmpty().mapNotNull { d ->
                val e = d as? Map<*, *> ?: return@mapNotNull null
                val n = (e["name"] as? String)?.takeIf(Spaces::validName) ?: return@mapNotNull null
                FolderPage.Entry(n, 0L, (e["mtime"] as? Number)?.toLong() ?: 0L, dir = true)
            }
            val label = (m["label"] as? String)?.ifBlank { null } ?: u.label
            val where = if (sub.isEmpty()) "" else " / " + FolderPage.esc(sub.trimEnd('/').replace("/", " / "))
            return FolderPage.render(
                FolderPage.esc(label) + "'s folder" + where, (m["used"] as? Number)?.toLong() ?: 0L, (m["quota"] as? Number)?.toLong() ?: 0L,
                dirs + files, top = logout("../".repeat(sub.count { it == '/' })), up = sub.isNotEmpty(),
            )
        } catch (e: MiniJson.BadJson) {
            throw IOException("bad folder list: " + e.message, e)
        } finally {
            c.disconnect()
        }
    }

    private fun download(req: Request, u: User, name: String): Response {
        val c = open(u.source, req.method, target(u, name))
        req.header("range")?.let { c.setRequestProperty("Range", it) }
        req.header("if-range")?.let { c.setRequestProperty("If-Range", it) }
        val code = c.responseCode
        if (code != 200 && code != 206) {
            val range = c.getHeaderField("Content-Range")
            c.disconnect()
            return when (code) {
                404 -> Response.text(404, "No such file.\n")
                409 -> Response.text(401, "Your login changed: reload the page.\n")
                416 -> Response.text(416, "range not satisfiable\n").also { r -> range?.let { r.header("Content-Range", it) } }
                else -> Response.text(502, "Your folder's device answered with an error ($code).\n")
            }
        }
        val length = c.getHeaderField("Content-Length")?.toLongOrNull()
        if (length == null || length < 0) {
            c.disconnect()
            return Response.text(502, "Your folder's device did not say the file's size.\n")
        }
        if (req.method == "HEAD") c.disconnect()
        val type = Mime.of(name)
        val inline = req.query.containsKey("view") && (type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/"))
        val r = Response(code, Response.Body.Stream(length) { c.inputStream })
            .header("Content-Type", if (inline) type else "application/octet-stream")
            .header("Content-Disposition", (if (inline) "inline" else "attachment") + "; filename*=UTF-8''" + Http.encodePath(name))
            .header("Accept-Ranges", "bytes")
        for (h in listOf("Content-Range", "ETag", "Last-Modified")) c.getHeaderField(h)?.let { r.header(h, it) }
        return r.header("X-Content-Type-Options", "nosniff").header("X-Robots-Tag", "noindex")
            .header("Referrer-Policy", "no-referrer").header("Cache-Control", "private, no-store")
    }

    private fun upload(req: Request, u: User, name: String, client: String): Response {
        val length = req.header("content-length")?.toLongOrNull() ?: return Response.text(411, "the upload needs a Content-Length\n")
        val c = open(u.source, "PUT", target(u, name))
        try {
            val cutOff = sendBody(c, req, length)
            val code = c.responseCode
            val answer = read(if (code < 400) c.inputStream else c.errorStream, ANSWER_MAX)
            if (code == 201 || code == 204) {
                log("folder login: " + u.label + "'s folder: upload " + name + " (" + length + " bytes) from " + client)
                return Response.json(201, answer.ifEmpty { "{}" })
            }
            return refused(code, answer, cutOff)
        } finally {
            c.disconnect()
        }
    }

    /** Streams the upload to the tablet; the error when it stopped early (the tablet may have answered already). */
    private fun sendBody(c: HttpURLConnection, req: Request, length: Long): IOException? {
        c.doOutput = true
        c.setFixedLengthStreamingMode(length)
        c.setRequestProperty("Content-Type", "application/octet-stream")
        var cutOff: IOException? = null
        try {
            c.outputStream.use { copy(req.acceptBody(), it, length) }
        } catch (e: IOException) {
            cutOff = e
        }
        return cutOff
    }

    private fun refused(code: Int, answer: String, cutOff: IOException?): Response = when {
        code == 409 -> Response.text(401, "Your login changed: reload the page.\n")
        code == 413 || code == 507 -> Response.text(507, errorOf(answer) ?: "This folder is full. Delete something first.\n")
        cutOff != null -> throw IOException("the upload was cut off", cutOff)
        else -> Response.text(if (code in 400..499) code else 502, errorOf(answer) ?: "The upload failed ($code).\n")
    }

    private fun remove(u: User, name: String, client: String): Response {
        val c = open(u.source, "DELETE", target(u, name))
        try {
            return when (val code = c.responseCode) {
                200, 204 -> {
                    log("folder login: " + u.label + "'s folder: deleted " + name + " from " + client)
                    Response.empty(204)
                }
                404 -> Response.text(404, "No such file.\n")
                409 -> Response.text(401, "Your login changed: reload the page.\n")
                else -> Response.text(502, "Could not delete it ($code).\n")
            }
        } finally {
            c.disconnect()
        }
    }

    // ---- sessions and wrong logins -------------------------------------------------------------------------

    private fun session(u: User, expires: Long) = u.epoch.toString() + "." + expires + "." + mac(u, u.epoch, expires)

    private fun mac(u: User, epoch: Long, expires: Long) = hmacHex(settings()["secret"].orEmpty(), u.id + "|" + epoch + "|" + expires)

    private fun loggedIn(req: Request, u: User): Boolean {
        val v = req.header("cookie").orEmpty().split(';').map { it.trim() }
            .firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=') ?: return false
        val p = v.split('.')
        if (p.size != 3) return false
        val epoch = p[0].toLongOrNull() ?: return false
        val expires = p[1].toLongOrNull() ?: return false
        return epoch == u.epoch && expires > now() && MessageDigest.isEqual(p[2].toByteArray(), mac(u, epoch, expires).toByteArray())
    }

    private fun cookie(u: User, value: String, maxAge: Long, secure: Boolean) =
        "$COOKIE=$value; Path=$PREFIX${u.id}/; Max-Age=$maxAge; HttpOnly; SameSite=Lax" + if (secure) "; Secure" else ""

    private fun loggedOut(u: User, secure: Boolean): Response {
        pull(0L, u.source)
        return loginPage(200, "Your login was changed. Log in with the new name and password.", u.source)
            .header("Set-Cookie", cookie(u, "", 0, secure))
    }

    private fun locked(key: String): Boolean = synchronized(failures) {
        val list = failures[key] ?: return false
        list.removeAll { it <= now() - LOCK_MS }
        if (list.isEmpty()) failures.remove(key)
        list.size >= (if ('|' in key) MAX_FAILS else MAX_FAILS_PER_ADDRESS)
    }

    private fun failed(key: String) = synchronized(failures) {
        failures.getOrPut(key) { mutableListOf() }.add(now())
        if (failures.size > MAX_TRACKED) failures.keys.take(failures.size - MAX_TRACKED).forEach(failures::remove)
    }

    // ---- pages and helpers ---------------------------------------------------------------------------------

    private fun loginPage(status: Int, message: String, source: Source): Response = Response.html(
        status,
        """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><title>Your folder</title><style>
:root{color-scheme:light dark;--bg:#f6f7f9;--card:#fff;--fg:#111827;--muted:#6b7280;--line:#e5e7eb;--accent:#2563eb;--bad:#dc2626}
@media (prefers-color-scheme:dark){:root{--bg:#0f1115;--card:#181b21;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#60a5fa;--bad:#f87171}}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,sans-serif}main{max-width:380px;margin:0 auto;padding:48px 16px}
h1{font-size:22px;margin:0 0 4px}.m{color:var(--muted);margin:0 0 18px}.e{color:var(--bad);margin:0 0 14px}
form{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:18px}label{display:block;font-weight:600;margin:0 0 12px}
input{display:block;width:100%;box-sizing:border-box;margin-top:6px;padding:10px 12px;border:1px solid var(--line);border-radius:8px;background:var(--bg);color:inherit;font:inherit}
button{width:100%;padding:12px;border:0;border-radius:10px;background:var(--accent);color:#fff;font:inherit;font-weight:600;cursor:pointer}
</style></head><body><main><h1>Your folder</h1><p class="m">Log in with the name and password you chose in WhatsApp.</p>
${if (message.isEmpty()) "" else "<p class=\"e\">" + FolderPage.esc(message) + "</p>"}<form method="post" action="?login">
<label>Name<input name="name" autocomplete="username" autocapitalize="none" required></label>
<label>Password<input name="password" type="password" autocomplete="current-password" required></label>
<button type="submit">Log in</button></form>
<p class="m" style="margin-top:14px">Forgot them? Send <b>${source.trigger} resetlogin &lt;new name&gt; &lt;new password&gt;</b> in WhatsApp.</p></main></body></html>""",
    ).header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").header("X-Robots-Tag", "noindex")
        .header("X-Content-Type-Options", "nosniff").header("X-Frame-Options", "DENY")
        .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")

    private fun offline(e: IOException): Response {
        log("folder login: the folders' device could not be reached: " + (e.message ?: e.javaClass.simpleName))
        return Response.text(503, "Your folder's device can't be reached right now. Try again in a few minutes.\n")
            .header("Cache-Control", "no-store").header("Retry-After", "60")
    }

    /** A path inside a folder: each part a plain name (no "..", no hidden files). */
    private fun validPath(p: String) = p.length <= PATH_MAX && p.split('/').all(Spaces::validName)

    private fun notFound() = Response.text(404, "This link does not exist.\n").header("Cache-Control", "no-store")

    private fun errorOf(answer: String): String? =
        ((runCatching { MiniJson.parse(answer) }.getOrNull() as? Map<*, *>)?.get("error") as? String)?.let { "$it\n" }

    private fun hex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val PREFIX = "/u/"
        private const val COOKIE = "nsu"
        private val ID = Regex("^[0-9a-f]{32}$")
        private val HEX = Regex("^[0-9a-f]{2,128}$")
        private const val HASH_HEX = 64
        private const val MIN_ITER = 10_000L
        private const val MAX_ITER = 1_000_000L
        private const val KEY_BYTES = 32
        private const val FRESH_MS = 60_000L
        private const val MIN_PULL_MS = 10_000L
        private const val SESSION_MS = 30L * 24 * 60 * 60 * 1000
        private const val LOCK_MS = 15L * 60 * 1000
        private const val MAX_FAILS = 5
        private const val MAX_FAILS_PER_ADDRESS = 20
        private const val MAX_TRACKED = 2000
        private const val CONNECT_MS = 5_000
        private const val READ_MS = 30_000
        private const val FORM_MAX = 4 * 1024
        private const val PATH_MAX = 1000
        private const val USERS_MAX = 1 shl 20
        private const val LIST_MAX = 4 shl 20
        private const val ANSWER_MAX = 64 * 1024
        /** The log-out button; [back] leads from a subfolder to the folder's home page ("" there). */
        private fun logout(back: String) = "<form method=\"post\" action=\"$back?logout\" style=\"margin:0 0 14px\">" +
            "<button class=\"b\" style=\"width:auto;padding:0 14px\" type=\"submit\">Log out</button></form>"

        /** HMAC-SHA256 of [message] (UTF-8) with [key]'s own text (UTF-8) as the key, in lowercase hex. */
        fun hmacHex(key: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
            return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
        }

        private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        private fun read(input: InputStream?, max: Int): String {
            if (input == null) return ""
            return input.use {
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = it.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw IOException("the device's answer is too long")
                }
                out.toString("UTF-8")
            }
        }

        private fun copy(input: InputStream, out: java.io.OutputStream, length: Long) {
            val buf = ByteArray(256 * 1024)
            var left = length
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("the upload ended early")
                out.write(buf, 0, n)
                left -= n
            }
        }
    }
}
