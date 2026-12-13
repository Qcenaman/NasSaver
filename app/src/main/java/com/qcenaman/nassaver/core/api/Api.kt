package com.qcenaman.nassaver.core.api

import com.qcenaman.nassaver.core.PcWaker
import com.qcenaman.nassaver.core.fs.DriveNames
import com.qcenaman.nassaver.core.fs.FileOps
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.fs.VirtualFs.Node
import com.qcenaman.nassaver.core.http.Request
import com.qcenaman.nassaver.core.http.Response
import com.qcenaman.nassaver.core.share.Notes
import com.qcenaman.nassaver.core.share.Shares
import java.io.File
import java.util.Locale

/** JSON endpoints for the web page: folder listings, search and share links. File changes go through WebDAV. */
class Api(
    private val fs: VirtualFs,
    private val waker: PcWaker? = null,
    private val driveNames: DriveNames? = null,
    private val shares: Shares? = null,
    /** The public "https://…" address share links have right now, if any. */
    private val publicUrl: () -> String? = { null },
    private val searchLimit: Int = 300,
    private val searchBudgetMs: Long = 8000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun handle(req: Request, sub: String): Response {
        if (sub == "/wol" && waker != null) return wol(req, waker)
        if (sub == "/drive-name" && driveNames != null) return driveName(req, driveNames)
        if (sub == "/shares" && shares != null) return shares(req, shares)
        if (sub == "/notes" && shares != null) return notes(req, shares)
        if (req.method != "GET") return Response.text(405, "method not allowed\n")
        return when (sub) {
            "/list" -> list(req.query["path"] ?: "/")
            "/search" -> search(req.query["path"] ?: "/", req.query["q"].orEmpty())
            else -> Response.text(404, "not found\n")
        }
    }

    private fun wol(req: Request, waker: PcWaker): Response = when (req.method) {
        "GET" -> Response.json(200, "{\"mac\":" + (waker.mac?.let(Json::str) ?: "null") + "}")
        "POST" -> if (req.header("x-nassaver") == null) {
            // A browser won't add this header on a request sent from another site.
            Response.json(403, "{\"error\":\"forbidden\"}")
        } else when (val r = waker.wake(req.query["mac"])) {
            is PcWaker.Result.Sent -> Response.json(200, "{\"sent\":true,\"mac\":" + Json.str(r.mac) + "}")
            PcWaker.Result.NoMac -> Response.json(409, "{\"error\":\"no computer saved yet\"}")
            PcWaker.Result.BadMac -> Response.json(400, "{\"error\":\"that is not a MAC address\"}")
            PcWaker.Result.NoNetwork -> Response.json(503, "{\"error\":\"the TV has no network\"}")
        }
        else -> Response.text(405, "method not allowed\n")
    }

    private fun driveName(req: Request, names: DriveNames): Response {
        if (req.method != "POST") return Response.text(405, "method not allowed\n")
        if (req.header("x-nassaver") == null) return Response.json(403, "{\"error\":\"forbidden\"}")
        val error = names.rename(req.query["drive"].orEmpty(), req.query["name"].orEmpty())
            ?: return run { fs.invalidate(); Response.json(200, "{\"ok\":true}") }
        return Response.json(400, "{\"error\":" + Json.str(error) + "}")
    }

    /**
     * GET lists the links; DELETE ?token= removes one. POST ?path=&days= makes one for a file, with &kind=folder for a
     * folder, and ?kind=list&title=&days= for the videos and music whose paths are the body's lines.
     */
    private fun shares(req: Request, shares: Shares): Response {
        if (req.method == "GET") {
            return Response.json(
                200,
                "{\"public\":" + (publicUrl()?.let(Json::str) ?: "null") +
                    ",\"shares\":[" + shares.list().joinToString(",") { shareJson(shares, it) } + "]}",
            )
        }
        if (req.method != "POST" && req.method != "DELETE") return Response.text(405, "method not allowed\n")
        if (req.header("x-nassaver") == null) return Response.json(403, "{\"error\":\"forbidden\"}")
        if (req.method == "DELETE") {
            return if (shares.delete(req.query["token"].orEmpty())) Response.json(200, "{\"ok\":true}")
            else Response.json(404, "{\"error\":\"no such link\"}")
        }
        val days = req.query["days"].orEmpty().ifEmpty { "0" }.toIntOrNull()
        if (days == null || days < 0 || days > Shares.MAX_DAYS) return Response.json(400, "{\"error\":\"days must be 0 to ${Shares.MAX_DAYS}\"}")
        val share = when (req.query["kind"]) {
            "folder" -> shares.createFolder(req.query["path"].orEmpty(), days)
                ?: return Response.json(400, "{\"error\":\"only a folder on a drive can get a folder link\"}")
            "list" -> shares.createList(req.bodyText(LIST_BODY_MAX).lines().filter { it.isNotBlank() }, req.query["title"].orEmpty(), days)
                ?: return Response.json(400, "{\"error\":\"pick 1 to ${Shares.MAX_ITEMS} videos or songs\"}")
            else -> shares.create(req.query["path"].orEmpty(), days)
                ?: return Response.json(400, "{\"error\":\"only a file can get a link\"}")
        }
        return Response.json(201, shareJson(shares, share))
    }

    /**
     * For the owner: a video's or song's description and comments (?path= in the web page, or ?token= of its file link),
     * or a list or folder link's intro (?token=). GET reads; POST sets the description (the body) or ?comments=on|off;
     * DELETE &id= removes a comment.
     */
    private fun notes(req: Request, shares: Shares): Response {
        if (req.method != "GET" && req.header("x-nassaver") == null) return Response.json(403, "{\"error\":\"forbidden\"}")
        val (key, file) = req.query["path"]?.let { p ->
            val f = (fs.resolve(p) as? Node.Item)?.file?.takeIf { it.isFile && Shares.isMedia(it.name) }
                ?: return Response.json(404, "{\"error\":\"only a video or song has a description\"}")
            Notes.fileKey(f) to true
        } ?: shares.noteKey(req.query["token"].orEmpty()) ?: return Response.json(404, "{\"error\":\"no such link\"}")
        val notes = shares.notes
        return when (req.method) {
            "GET" -> Response.json(200, noteJson(notes.of(key), file))
            "POST" -> {
                val on = req.query["comments"]
                if (on != null && !file) return Response.json(400, "{\"error\":\"comments belong to each video or song\"}")
                Response.json(200, noteJson(on?.let { notes.setCommentsOn(key, it == "on") } ?: notes.describe(key, req.bodyText(DESCRIPTION_BODY_MAX)), file))
            }
            "DELETE" -> if (notes.deleteComment(key, req.query["id"].orEmpty())) Response.json(200, noteJson(notes.of(key), file))
                else Response.json(404, "{\"error\":\"no such comment\"}")
            else -> Response.text(405, "method not allowed\n")
        }
    }

    /** [file]: a video's or song's own notes; otherwise a list or folder link's intro, which has no comments. */
    private fun noteJson(n: Notes.Note, file: Boolean): String = "{\"kind\":" + Json.str(if (file) "file" else "list") +
        ",\"description\":" + Json.str(n.description) + ",\"comments_on\":" + n.commentsOn +
        ",\"comments\":[" + n.comments.asReversed().joinToString(",") { c ->
            "{\"id\":" + Json.str(c.id) + ",\"time\":" + c.time + ",\"ip\":" + Json.str(c.ip) + ",\"name\":" + Json.str(c.name) +
                ",\"shown\":" + Json.str(c.shown) + ",\"text\":" + Json.str(c.text) + "}"
        } + "]}"

    private fun shareJson(shares: Shares, s: Shares.Share): String {
        val info = shares.infoOf(s)
        return "{\"token\":" + Json.str(s.token) +
            ",\"kind\":" + Json.str(s.kind.name.lowercase(Locale.ROOT)) +
            ",\"url\":" + Json.str(Shares.urlOf(s)) +
            ",\"link\":" + (publicUrl()?.let { Json.str(it + Shares.urlOf(s)) } ?: "null") +
            ",\"name\":" + Json.str(info.name) +
            ",\"path\":" + (info.path?.let(Json::str) ?: "null") +
            ",\"size\":" + info.size + ",\"count\":" + info.count +
            ",\"missing\":" + info.missing + ",\"media\":" + info.media +
            ",\"comments\":" + shares.commentsOf(s) +
            ",\"created\":" + s.created + ",\"expires\":" + s.expires + ",\"downloads\":" + s.downloads + ",\"plays\":" + s.plays + "}"
    }

    private fun list(path: String): Response {
        val node = fs.resolve(path) ?: return Response.json(404, "{\"error\":\"not found\"}")
        val sb = StringBuilder("{\"path\":").append(Json.str(pathOf(node))).append(",\"entries\":[")
        when (node) {
            Node.Root -> fs.drives().forEachIndexed { i, d ->
                if (i > 0) sb.append(',')
                sb.append("{\"name\":").append(Json.str(d.name)).append(",\"dir\":true,\"drive\":true")
                    .append(",\"size\":0,\"mtime\":").append(d.root.lastModified())
                    .append(",\"free\":").append(d.root.usableSpace)
                    .append(",\"total\":").append(d.root.totalSpace).append('}')
            }
            is Node.Item -> {
                if (!node.file.isDirectory) return Response.json(400, "{\"error\":\"not a folder\"}")
                val files = node.file.listFiles() ?: return Response.json(403, "{\"error\":\"cannot read folder\"}")
                val sorted = files.filter { !FileOps.isHidden(it.name) }
                    .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
                sorted.forEachIndexed { i, f ->
                    if (i > 0) sb.append(',')
                    entry(sb, f.name, f)
                }
                sb.append("],\"free\":").append(node.drive.root.usableSpace)
                    .append(",\"total\":").append(node.drive.root.totalSpace).append('}')
                return Response.json(200, sb.toString())
            }
        }
        sb.append("]}")
        return Response.json(200, sb.toString())
    }

    private fun search(path: String, q: String): Response {
        val words = q.lowercase(Locale.ROOT).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return Response.json(400, "{\"error\":\"empty search\"}")
        val start = fs.resolve(path) ?: return Response.json(404, "{\"error\":\"not found\"}")
        val queue = ArrayDeque<Node.Item>()
        when (start) {
            Node.Root -> fs.drives().forEach { queue.add(Node.Item(it, it.root, "")) }
            is Node.Item -> queue.add(start)
        }
        val deadline = now() + searchBudgetMs
        val results = StringBuilder()
        var found = 0
        var scanned = 0
        var truncated = false
        loop@ while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val children = dir.file.listFiles() ?: continue
            for (f in children) {
                if (FileOps.isHidden(f.name)) continue
                scanned++
                val child = fs.child(dir, f.name)
                val name = f.name.lowercase(Locale.ROOT)
                if (words.all { name.contains(it) }) {
                    if (found == searchLimit) { truncated = true; break@loop }
                    if (found > 0) results.append(',')
                    entry(results, f.name, f, child.path)
                    found++
                }
                if (f.isDirectory) queue.add(child)
            }
            if (now() > deadline) { truncated = queue.isNotEmpty(); break }
        }
        return Response.json(
            200,
            "{\"results\":[$results],\"truncated\":$truncated,\"scanned\":$scanned}",
        )
    }

    private fun entry(sb: StringBuilder, name: String, f: File, path: String? = null) {
        val dir = f.isDirectory
        sb.append("{\"name\":").append(Json.str(name))
        if (path != null) sb.append(",\"path\":").append(Json.str(path))
        sb.append(",\"dir\":").append(dir)
            .append(",\"size\":").append(if (dir) 0 else f.length())
            .append(",\"mtime\":").append(f.lastModified()).append('}')
    }

    private fun pathOf(node: Node) = when (node) {
        Node.Root -> "/"
        is Node.Item -> node.path
    }
}

/** Most bytes of file paths a list link may be made from. */
private const val LIST_BODY_MAX = 256 * 1024
private const val DESCRIPTION_BODY_MAX = 64 * 1024

object Json {
    fun str(s: String): String = buildString(s.length + 2) {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append(String.format(Locale.ROOT, "\\u%04x", c.code)) else append(c)
        }
        append('"')
    }
}
