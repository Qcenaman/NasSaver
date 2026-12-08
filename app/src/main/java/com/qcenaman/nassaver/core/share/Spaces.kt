package com.qcenaman.nassaver.core.share

import com.qcenaman.nassaver.core.dav.WebDav
import com.qcenaman.nassaver.core.fs.FileOps
import com.qcenaman.nassaver.core.fs.Mime
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.http.Http
import com.qcenaman.nassaver.core.http.Request
import com.qcenaman.nassaver.core.http.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.nio.file.Files
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Private folders: a random token opens one folder, and nothing else, without the login.
 * Whoever has the link can list, upload, download and delete files there, up to the folder's size limit.
 */
class Spaces(
    private val fs: VirtualFs,
    private val store: Shares.Store,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    /** [dir] is the real folder on a drive; [quota] is its size limit in bytes. */
    data class Space(val token: String, val name: String, val dir: String, val quota: Long, val created: Long) {
        fun encode() = "$created|$quota|$name|$dir"

        companion object {
            fun decode(token: String, s: String): Space? {
                val p = s.split('|', limit = 4)
                if (p.size != 4) return null
                return Space(token, p[2], p[3], p[1].toLongOrNull() ?: return null, p[0].toLongOrNull() ?: return null)
            }
        }
    }

    private val random = SecureRandom()
    private var cache: MutableMap<String, Space>? = null

    private fun all(): MutableMap<String, Space> = cache ?: LinkedHashMap<String, Space>().also { m ->
        store.load().forEach { (token, v) -> Space.decode(token, v)?.let { m[token] = it } }
        cache = m
    }

    private fun persist() = store.save(all().mapValues { it.value.encode() })

    /**
     * Gives [dir] (a real folder on a connected drive, made when missing) a private link with a limit of [quota] bytes.
     * A folder that already has one keeps its link; only its name and limit change. Null when [dir] is not on a drive.
     */
    @Synchronized
    fun create(name: String, dir: File, quota: Long = DEFAULT_QUOTA): Space? {
        val d = dir.absoluteFile.normalize()
        val drive = fs.drives().firstOrNull { FileOps.isInside(d, it.root) } ?: return null
        if (d.path == drive.root.absoluteFile.normalize().path) return null
        if (!d.isDirectory && !d.mkdirs()) return null
        val clean = name.replace('|', ' ').filter { it.code >= 32 && it.code != 127 }.trim().take(60).ifEmpty { d.name }
        val q = quota.coerceIn(MIN_QUOTA, MAX_QUOTA)
        val old = all().values.firstOrNull { it.dir == d.path }
        val space = old?.copy(name = clean, quota = q) ?: Space(newToken(), clean, d.path, q, now())
        all()[space.token] = space
        persist()
        if (old == null) log("private folder made for $clean (${q / MB} MB)")
        return space
    }

    private fun newToken() = ByteArray(TOKEN_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    @Synchronized
    fun list(): List<Space> = all().values.toList()

    /** Removes the link only; the files stay where they are. */
    @Synchronized
    fun delete(token: String): Boolean {
        val removed = all().remove(token) ?: return false
        persist()
        log("private folder link removed for ${removed.name}")
        return true
    }

    @Synchronized
    fun find(token: String): Space? = all()[token]

    /** The folder, while its drive is connected. */
    fun dirOf(space: Space): File? = File(space.dir).takeIf { d -> d.isDirectory && fs.drives().any { FileOps.isInside(d, it.root) } }

    /** Bytes the folder holds, everything below it included. */
    fun used(space: Space): Long = sizeOf(File(space.dir))

    private fun sizeOf(f: File): Long =
        if (f.isDirectory && !Files.isSymbolicLink(f.toPath())) f.listFiles()?.sumOf(::sizeOf) ?: 0L else f.length()

    /** The public route: [rest] is what follows "/f/": the token, then "/" for the folder's page or "/<file name>". */
    fun serve(req: Request, rest: String): Response {
        val token = rest.substringBefore('/')
        val space = find(token) ?: return notFound()
        if (!rest.contains('/')) return Response.redirect(PREFIX + token + "/").header("Cache-Control", "no-store")
        val dir = dirOf(space) ?: return Response.text(503, "This folder's drive is not connected right now.\n").header("Cache-Control", "no-store")
        val name = rest.substringAfter('/')
        if (name.isEmpty()) return if (req.method == "GET" || req.method == "HEAD") page(space, dir) else notAllowed("GET, HEAD")
        if (!validName(name)) return Response.text(400, "bad file name\n")
        val f = File(dir, name)
        return when (req.method) {
            "GET", "HEAD" -> download(req, f)
            "PUT" -> upload(req, space, dir, f)
            "DELETE" -> remove(req, space, f)
            else -> notAllowed("GET, HEAD, PUT, DELETE")
        }
    }

    private fun download(req: Request, f: File): Response {
        if (!f.isFile) return notFound()
        val length = f.length()
        val tag = "\"" + length.toString(16) + "-" + f.lastModified().toString(16) + "\""
        val type = Mime.of(f.name)
        val inline = req.query.containsKey("view") && (type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/"))
        val headers = linkedMapOf(
            "Content-Type" to if (inline) type else "application/octet-stream",
            "Content-Disposition" to (if (inline) "inline" else "attachment") + "; filename*=UTF-8''" + enc(f.name),
            "Accept-Ranges" to "bytes",
            "ETag" to tag,
            "X-Content-Type-Options" to "nosniff",
            "X-Robots-Tag" to "noindex",
            "Referrer-Policy" to "no-referrer",
            "Cache-Control" to "private, no-store",
        )
        val range = req.header("range")?.let { WebDav.parseRange(it, length) }
        if (range == WebDav.RANGE_INVALID) return Response.text(416, "range not satisfiable\n").header("Content-Range", "bytes */$length")
        val partial = range != null && (req.header("if-range") == null || req.header("if-range") == tag)
        if (partial) {
            val (start, end) = range!!
            headers["Content-Range"] = "bytes $start-$end/$length"
            return Response(206, Response.Body.Stream(end - start + 1) { f.inputStream().also { skip(it, start) } }, headers)
        }
        return Response(200, Response.Body.Stream(length) { f.inputStream() }, headers)
    }

    private fun upload(req: Request, space: Space, dir: File, target: File): Response {
        if (target.isDirectory) return Response.text(409, "a folder has that name\n")
        val free = space.quota - (used(space) - if (target.isFile) target.length() else 0L)
        val declared = req.header("content-length")?.toLongOrNull()
        if (declared != null && declared > free) return full(space)
        val existed = target.exists()
        val temp = File(dir, FileOps.TEMP_PREFIX + UUID.randomUUID())
        var size = 0L
        var tooBig = false
        try {
            val body = req.acceptBody()
            temp.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = body.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > free) { tooBig = true; break }
                    out.write(buf, 0, n)
                }
            }
        } catch (e: IOException) {
            temp.delete()
            if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true) return Response.text(507, "the drive is full\n")
            throw e
        }
        if (tooBig) {
            temp.delete()
            return full(space)
        }
        if (existed && !target.delete()) {
            temp.delete()
            return Response.text(409, "cannot replace ${target.name}\n")
        }
        if (!temp.renameTo(target)) {
            temp.delete()
            return Response.text(500, "cannot save ${target.name}\n")
        }
        log("${space.name}'s folder: upload ${target.name} ($size bytes) from ${req.remote}")
        return Response.empty(if (existed) 204 else 201)
    }

    private fun remove(req: Request, space: Space, f: File): Response {
        if (!f.isFile) return notFound()
        if (!f.delete()) return Response.text(500, "could not delete ${f.name}\n")
        log("${space.name}'s folder: deleted ${f.name} from ${req.remote}")
        return Response.empty(204)
    }

    private fun page(space: Space, dir: File): Response {
        val files = dir.listFiles().orEmpty().filter { it.isFile && validName(it.name) }.sortedByDescending { it.lastModified() }
        val used = used(space)
        val pct = if (space.quota > 0) (used * 100 / space.quota).coerceIn(0, 100) else 100
        val day = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val rows = files.joinToString("") { f ->
            val u = Http.encodePath(f.name)
            val type = Mime.of(f.name)
            val thumb = when {
                type.startsWith("image/") -> "<img src=\"$u?view\" alt=\"\" loading=\"lazy\">"
                type.startsWith("video/") -> "<span class=\"ic\">🎬</span>"
                else -> "<span class=\"ic\">📄</span>"
            }
            "<li>$thumb<div class=\"n\"><a href=\"$u?view\" target=\"_blank\" rel=\"noreferrer\">${esc(f.name)}</a>" +
                "<small>${size(f.length())} · ${day.format(Date(f.lastModified()))}</small></div>" +
                "<a class=\"b\" href=\"$u\" title=\"Download\">⬇</a>" +
                "<button class=\"b\" data-n=\"${esc(f.name)}\" title=\"Delete\">✕</button></li>"
        }
        val title = esc(space.name) + "'s folder"
        val html = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><title>$title</title><style>
:root{color-scheme:light dark;--bg:#f6f7f9;--card:#fff;--fg:#111827;--muted:#6b7280;--line:#e5e7eb;--accent:#2563eb;--bad:#dc2626}
@media (prefers-color-scheme:dark){:root{--bg:#0f1115;--card:#181b21;--fg:#e5e7eb;--muted:#9ca3af;--line:#2a2f37;--accent:#60a5fa;--bad:#f87171}}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,sans-serif}main{max-width:720px;margin:0 auto;padding:24px 16px}
h1{font-size:22px;margin:0 0 4px}.m{color:var(--muted);margin:0 0 8px}.bar{height:8px;background:var(--line);border-radius:4px;overflow:hidden;margin:0 0 18px}
.bar i{display:block;height:100%;background:var(--accent)}.full .bar i{background:var(--bad)}
.up{display:block;padding:12px;border-radius:10px;background:var(--accent);color:#fff;font-weight:600;text-align:center;cursor:pointer}.up input{display:none}
ul{list-style:none;padding:0;margin:16px 0 0}li{display:flex;align-items:center;gap:12px;background:var(--card);border:1px solid var(--line);border-radius:10px;padding:8px;margin:0 0 8px}
li img,.ic{width:56px;height:56px;border-radius:6px;object-fit:cover;flex:none;display:flex;align-items:center;justify-content:center;font-size:28px;background:var(--line)}
.n{flex:1;min-width:0}.n a{color:inherit;display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.n small{color:var(--muted)}
.b{flex:none;width:40px;height:40px;border:1px solid var(--line);border-radius:8px;background:transparent;color:inherit;font-size:18px;display:flex;align-items:center;justify-content:center;text-decoration:none;cursor:pointer}
</style></head><body><main class="${if (pct >= 100) "full" else ""}"><h1>$title</h1>
<p class="m">${size(used)} of ${size(space.quota)} used</p><div class="bar"><i style="width:$pct%"></i></div>
<label class="up">Upload files<input id="f" type="file" multiple></label><p id="st" class="m"></p>
${if (rows.isEmpty()) "<p class=\"m\">No files yet.</p>" else "<ul>$rows</ul>"}
</main><script>
const st=document.getElementById('st');
document.getElementById('f').onchange=async e=>{
 let ok=true;
 for(const file of e.target.files){
  ok=await new Promise(done=>{const x=new XMLHttpRequest();x.open('PUT',encodeURIComponent(file.name));
   x.upload.onprogress=p=>{if(p.lengthComputable)st.textContent=file.name+': '+Math.round(p.loaded*100/p.total)+'%'};
   x.onload=()=>{const good=x.status<300;st.textContent=good?file.name+' uploaded':file.name+': '+x.responseText;done(good)};
   x.onerror=()=>{st.textContent=file.name+': upload failed';done(false)};x.send(file)})&&ok;
 }
 if(ok)location.reload();
};
document.querySelectorAll('button[data-n]').forEach(b=>b.onclick=async()=>{
 if(!confirm('Delete '+b.dataset.n+'?'))return;
 const r=await fetch(encodeURIComponent(b.dataset.n),{method:'DELETE'});
 if(r.ok)location.reload();else alert(await r.text());
});
</script></body></html>"""
        return Response.html(200, html)
            .header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer")
            .header("X-Robots-Tag", "noindex")
            .header("X-Content-Type-Options", "nosniff")
            .header("X-Frame-Options", "DENY")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src 'self'; connect-src 'self'; form-action 'none'; frame-ancestors 'none'")
    }

    private fun full(space: Space) =
        Response.text(507, "This folder is full (limit ${size(space.quota)}). Delete something first.\n")

    private fun notFound() = Response.text(404, "This link does not exist.\n").header("Cache-Control", "no-store")

    private fun notAllowed(allow: String) = Response.text(405, "method not allowed\n").header("Allow", allow)

    private fun skip(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) throw IOException("cannot seek")
            left -= s
        }
    }

    companion object {
        const val PREFIX = "/f/"
        const val MB = 1024L * 1024
        const val MIN_QUOTA = 100 * MB
        const val MAX_QUOTA = 5 * 1024 * MB
        const val DEFAULT_QUOTA = MAX_QUOTA
        private const val TOKEN_BYTES = 16

        /** The folder's page on this server: "/f/<token>/". */
        fun urlOf(space: Space) = PREFIX + space.token + "/"

        /** A file name the folder accepts: no folders, no hidden files, nothing that leaves the folder. */
        fun validName(n: String) = n.isNotBlank() && n.length <= 200 && !n.startsWith(".") &&
            n.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }

        fun size(b: Long): String = when {
            b >= 1024 * MB -> String.format(Locale.ROOT, "%.1f GB", b / (1024.0 * MB))
            b >= MB -> String.format(Locale.ROOT, "%.1f MB", b / MB.toDouble())
            else -> String.format(Locale.ROOT, "%d KB", (b + 1023) / 1024)
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
    }
}
