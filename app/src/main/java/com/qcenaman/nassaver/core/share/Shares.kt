package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.dav.WebDav
import com.qcenaman.nassaver.core.fs.FileOps
import com.qcenaman.nassaver.core.fs.Mime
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

/** Share links: a random token that opens one file without the login; videos and music play in the browser, any file downloads. */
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

    /** [file] is the real path on the drive; [expires] is 0 for a link that never expires; [plays] counts watch-page loads. */
    data class Share(val token: String, val file: String, val created: Long, val expires: Long, val downloads: Int, val plays: Int = 0) {
        // Plays ride along in the downloads field ("3,12") so links saved by older versions still load.
        fun encode() = "$created|$expires|" + (if (plays > 0) "$downloads,$plays" else "$downloads") + "|$file"

        companion object {
            fun decode(token: String, s: String): Share? {
                val p = s.split('|', limit = 4)
                if (p.size != 4) return null
                val counts = p[2].split(',', limit = 2)
                return Share(
                    token, p[3],
                    p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: return null,
                    counts[0].toIntOrNull() ?: return null, counts.getOrNull(1)?.let { it.toIntOrNull() ?: return null } ?: 0,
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
    private fun counted(token: String, play: Boolean = false) {
        val s = all()[token] ?: return
        all()[token] = if (play) s.copy(plays = s.plays + 1) else s.copy(downloads = s.downloads + 1)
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

    /**
     * The public route: [rest] is what follows "/s/", the token and optionally "/file name". Sends that file only.
     * For a video or music file a browser opening the link gets a watch page, and "?play" streams the file inline;
     * "?dl=1", HEAD and download apps (no text/html in Accept) get the plain download, as does every other file.
     */
    fun serve(req: Request, rest: String): Response {
        if (req.method != "GET" && req.method != "HEAD") return Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD")
        val share = find(rest.substringBefore('/')) ?: return notFound()
        val f = fileOf(share) ?: return notFound()
        val type = Mime.of(f.name)
        val media = (type.startsWith("video/") || type.startsWith("audio/")) && !req.query.containsKey("dl")
        if (media && opensAsPage(req)) {
            counted(share.token, play = true)
            return watchPage(f, type)
        }
        return send(req, share, f, type.takeIf { media && req.query.containsKey("play") })
    }

    /** A browser loading the link itself: no "?play", not a resumed piece, and it wants a page. */
    private fun opensAsPage(req: Request): Boolean {
        if (req.method != "GET" || req.header("range") != null || req.query.containsKey("play")) return false
        return req.header("accept").orEmpty().contains("text/html", ignoreCase = true)
    }

    /** Sends the file with Range support: as a download, or inline as [playType] for the player. */
    private fun send(req: Request, share: Share, f: File, playType: String?): Response {
        val length = f.length()
        val tag = "\"" + length.toString(16) + "-" + f.lastModified().toString(16) + "\""
        val headers = linkedMapOf(
            "Content-Type" to (playType ?: "application/octet-stream"),
            "Content-Disposition" to (if (playType != null) "inline" else "attachment") + "; filename*=UTF-8''" + URLEncoder.encode(f.name, "UTF-8").replace("+", "%20"),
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
        // A download counts once: when it starts from the beginning, not for each resumed piece. Playing is not a download.
        if (req.method == "GET" && start == 0L && playType == null) counted(share.token)
        if (partial) {
            val end = range!!.second
            headers["Content-Range"] = "bytes $start-$end/$length"
            return Response(206, Response.Body.Stream(end - start + 1) { f.inputStream().also { skip(it, start) } }, headers)
        }
        return Response(200, Response.Body.Stream(length) { f.inputStream() }, headers)
    }

    private fun notFound() = Response.text(404, "This link does not exist or has expired.\n").header("Cache-Control", "no-store")

    /**
     * A small page that plays the file. It only points at its own link ("?play" and "?dl=1" keep the path),
     * so nothing else on the NAS can be reached from it.
     */
    private fun watchPage(f: File, type: String): Response {
        val name = esc(f.name)
        val tag = if (type.startsWith("audio/")) "audio" else "video"
        val html = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><meta name="robots" content="noindex"><title>$name</title><style>
:root{color-scheme:dark;--bg:#0f1115;--card:#181b21;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#2563eb;--bad:#f87171}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,sans-serif;display:flex;min-height:100vh;align-items:center;justify-content:center}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:20px;width:min(1100px,calc(100vw - 32px));box-sizing:border-box;margin:16px 0}
h1{font-size:20px;margin:0 0 2px;overflow-wrap:anywhere}p{color:var(--muted);margin:0 0 14px}
video{display:block;width:100%;max-height:75vh;background:#000;border-radius:10px}audio{display:block;width:100%}
a.btn{display:block;margin-top:16px;padding:11px;border-radius:8px;background:var(--accent);color:#fff;font-weight:600;text-align:center;text-decoration:none}
:focus-visible{outline:3px solid var(--fg);outline-offset:3px}.err{color:var(--bad);margin:12px 0 0}
</style></head><body><div class="card"><h1>$name</h1><p>${Spaces.size(f.length())}</p>
<$tag id="m" controls playsinline preload="metadata" src="?play"></$tag>
<p id="e" class="err" hidden>Your browser can't play this format. Tap Download instead.</p>
<a class="btn" href="?dl=1">Download</a></div><script>
const m=document.getElementById('m'),bad=()=>{document.getElementById('e').hidden=false};
m.addEventListener('error',bad);if(m.error)bad();
</script></body></html>"""
        return Response.html(200, html)
            .header("X-Content-Type-Options", "nosniff")
            .header("X-Robots-Tag", "noindex")
            .header("Cache-Control", "private, no-store")
            .header("Referrer-Policy", "no-referrer")
            .header("X-Frame-Options", "DENY")
            .header(
                "Content-Security-Policy",
                "default-src 'none'; media-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
                    "form-action 'none'; base-uri 'none'; frame-ancestors 'none'",
            )
    }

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

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

        /** The link's path on this server: "/s/<token>/<file name>". */
        fun urlOf(share: Share) = PREFIX + share.token + "/" + Http.encodePath(File(share.file).name)
        const val MAX_DAYS = 3650
        private const val TOKEN_BYTES = 16
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
