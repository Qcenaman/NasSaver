package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.dav.WebDav
import com.qcenaman.nassaver.core.fs.FileOps
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.fs.VirtualFs.Node
import com.qcenaman.nassaver.core.http.Http
import com.qcenaman.nassaver.core.http.Request
import com.qcenaman.nassaver.core.http.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.security.SecureRandom

/** Share links: a random token that downloads one file without the login. */
class Shares(
    private val fs: VirtualFs,
    private val store: Store,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    /** Token -> [Share.encode]; kept across restarts. */
    interface Store {
        fun load(): Map<String, String>
        fun save(shares: Map<String, String>)
    }

    /** [file] is the real path on the drive; [expires] is 0 for a link that never expires. */
    data class Share(val token: String, val file: String, val created: Long, val expires: Long, val downloads: Int) {
        fun encode() = "$created|$expires|$downloads|$file"

        companion object {
            fun decode(token: String, s: String): Share? {
                val p = s.split('|', limit = 4)
                if (p.size != 4) return null
                return Share(
                    token, p[3],
                    p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: return null, p[2].toIntOrNull() ?: return null,
                )
            }
        }
    }

    private val random = SecureRandom()
    private var cache: MutableMap<String, Share>? = null

    private fun all(): MutableMap<String, Share> = cache ?: LinkedHashMap<String, Share>().also { m ->
        store.load().forEach { (token, v) -> Share.decode(token, v)?.let { m[token] = it } }
        cache = m
    }

    private fun persist() = store.save(all().mapValues { it.value.encode() })

    private fun expired(s: Share) = s.expires != 0L && s.expires <= now()

    /** Makes a link for the file at virtual [path], valid for [days] (0 = for ever); null when that is not a file. */
    fun create(path: String, days: Int): Share? {
        val node = fs.resolve(path) as? Node.Item ?: return null
        return createForFile(node.file, days)
    }

    /** The same for a real path on a connected drive ("/storage/1A2B-3C4D/a.zip"). */
    @Synchronized
    fun createForFile(file: File, days: Int): Share? {
        val f = file.absoluteFile.normalize()
        if (days < 0 || days > MAX_DAYS || !f.isFile || FileOps.isHidden(f.name)) return null
        if (fs.drives().none { FileOps.isInside(f, it.root) }) return null
        val t = now()
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val share = Share(token, f.path, t, if (days > 0) t + days * DAY_MS else 0L, 0)
        all()[token] = share
        persist()
        log("share link created for ${f.name}" + if (days > 0) " ($days days)" else "")
        return share
    }

    /** Every link that has not expired; expired ones are dropped for good. */
    @Synchronized
    fun list(): List<Share> {
        if (all().values.removeAll(::expired)) persist()
        return all().values.toList()
    }

    @Synchronized
    fun delete(token: String): Boolean {
        val removed = all().remove(token) ?: return false
        persist()
        log("share link deleted for ${File(removed.file).name}")
        return true
    }

    @Synchronized
    private fun find(token: String): Share? = all()[token]?.takeUnless(::expired)

    @Synchronized
    private fun counted(token: String) {
        val s = all()[token] ?: return
        all()[token] = s.copy(downloads = s.downloads + 1)
        persist()
    }

    /** The shared file, while it still exists on a connected drive. */
    fun fileOf(share: Share): File? = File(share.file).takeIf { f -> f.isFile && fs.drives().any { FileOps.isInside(f, it.root) } }

    /** Where the shared file is in the web page ("/USB drive/a.zip"); null when its drive is not connected. */
    fun pathOf(share: Share): String? {
        val f = File(share.file).absoluteFile.normalize()
        val drive = fs.drives().firstOrNull { FileOps.isInside(f, it.root) } ?: return null
        val rel = f.path.removePrefix(drive.root.absoluteFile.normalize().path).trim(File.separatorChar).replace(File.separatorChar, '/')
        return "/" + drive.name + if (rel.isEmpty()) "" else "/$rel"
    }

    /** The public route: [rest] is what follows "/s/", the token and optionally "/file name". Sends that file only. */
    fun serve(req: Request, rest: String): Response {
        if (req.method != "GET" && req.method != "HEAD") return Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD")
        val share = find(rest.substringBefore('/')) ?: return notFound()
        val f = fileOf(share) ?: return notFound()
        val length = f.length()
        val tag = "\"" + length.toString(16) + "-" + f.lastModified().toString(16) + "\""
        val headers = linkedMapOf(
            "Content-Type" to "application/octet-stream",
            "Content-Disposition" to "attachment; filename*=UTF-8''" + URLEncoder.encode(f.name, "UTF-8").replace("+", "%20"),
            "Accept-Ranges" to "bytes",
            "ETag" to tag,
            "X-Content-Type-Options" to "nosniff",
            "X-Robots-Tag" to "noindex",
            "Cache-Control" to "private, no-store",
        )
        val range = req.header("range")?.let { WebDav.parseRange(it, length) }
        if (range == WebDav.RANGE_INVALID) {
            return Response.text(416, "range not satisfiable\n").header("Content-Range", "bytes */$length")
        }
        val partial = range != null && (req.header("if-range") == null || req.header("if-range") == tag)
        val start = if (partial) range!!.first else 0L
        // A download counts once: when it starts from the beginning, not for each resumed piece.
        if (req.method == "GET" && start == 0L) counted(share.token)
        if (partial) {
            val end = range!!.second
            headers["Content-Range"] = "bytes $start-$end/$length"
            return Response(206, Response.Body.Stream(end - start + 1) { f.inputStream().also { skip(it, start) } }, headers)
        }
        return Response(200, Response.Body.Stream(length) { f.inputStream() }, headers)
    }

    private fun notFound() = Response.text(404, "This link does not exist or has expired.\n").header("Cache-Control", "no-store")

    private fun skip(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) throw IOException("cannot seek")
            left -= s
        }
    }

    companion object {
        const val PREFIX = "/s/"

        /** The link's path on this server: "/s/<token>/<file name>". */
        fun urlOf(share: Share) = PREFIX + share.token + "/" + Http.encodePath(File(share.file).name)
        const val MAX_DAYS = 3650
        private const val TOKEN_BYTES = 16
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
