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
import java.util.Locale

/**
 * Share links: a random token that opens, without the login, one file, a fixed list of videos and music, or the videos and
 * music in one folder (live). Videos and music play in the browser; any file downloads.
 */
class Shares(
    private val fs: VirtualFs,
    private val store: Store,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    notesStore: Store = Notes.Memory(),
    /** PrivaTube's player script and its parts, by file name (from the app's web folder); null when missing. */
    private val asset: (String) -> ByteArray? = { null },
) {
    /** Each video's and song's description and comments, and the intro of list and folder links. */
    val notes = Notes(notesStore, now)

    /** Token -> [Share.encode]; kept across restarts. */
    interface Store {
        fun load(): Map<String, String>
        fun save(shares: Map<String, String>)
    }

    enum class Kind { FILE, LIST, FOLDER }

    /**
     * [file] is the real path of the shared file, or of the folder for [Kind.FOLDER]; a [Kind.LIST] has its files in [items]
     * and its name in [title]. [expires] is 0 for a link that never expires; [plays] counts page loads.
     */
    data class Share(
        val token: String,
        val file: String,
        val created: Long,
        val expires: Long,
        val downloads: Int,
        val plays: Int = 0,
        val kind: Kind = Kind.FILE,
        val items: List<String> = emptyList(),
        val title: String = "",
    ) {
        // Plays ride along in the downloads field ("3,12") and the kind in the path field, so links saved by older versions still load.
        fun encode(): String {
            val target = when (kind) {
                Kind.FILE -> file
                Kind.FOLDER -> FOLDER_MARK + file
                Kind.LIST -> LIST_MARK + (listOf(title) + items).joinToString("\n")
            }
            return "$created|$expires|" + (if (plays > 0) "$downloads,$plays" else "$downloads") + "|$target"
        }

        companion object {
            // A real path never starts with '?', so these can't be mistaken for one.
            private const val FOLDER_MARK = "?folder\n"
            private const val LIST_MARK = "?list\n"

            fun decode(token: String, s: String): Share? {
                val p = s.split('|', limit = 4)
                if (p.size != 4) return null
                val counts = p[2].split(',', limit = 2)
                val share = Share(
                    token, p[3],
                    p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: return null,
                    counts[0].toIntOrNull() ?: return null, counts.getOrNull(1)?.let { it.toIntOrNull() ?: return null } ?: 0,
                )
                return when {
                    p[3].startsWith(FOLDER_MARK) -> share.copy(kind = Kind.FOLDER, file = p[3].removePrefix(FOLDER_MARK))
                    p[3].startsWith(LIST_MARK) -> p[3].removePrefix(LIST_MARK).split('\n').let { l ->
                        share.copy(kind = Kind.LIST, file = "", title = l[0], items = l.drop(1))
                    }
                    else -> share
                }
            }
        }
    }

    /** What the Links list shows about a link: [size] and [count] cover what a list or folder offers right now. */
    data class Info(val name: String, val path: String?, val size: Long, val count: Int, val missing: Boolean, val media: Boolean)

    private val random = SecureRandom()
    private var cache: MutableMap<String, Share>? = null

    private fun all(): MutableMap<String, Share> = cache ?: LinkedHashMap<String, Share>().also { m ->
        store.load().forEach { (token, v) -> Share.decode(token, v)?.let { m[token] = it } }
        cache = m
    }

    init {
        notes.adopt { token -> all()[token]?.takeIf { it.kind == Kind.FILE }?.let { File(it.file) } }
    }

    private fun persist() = store.save(all().mapValues { it.value.encode() })

    private fun expired(s: Share) = s.expires != 0L && s.expires <= now()

    private fun onDrive(f: File) = fs.drives().any { FileOps.isInside(f, it.root) }

    // Dot files (trash, pending downloads, NasSaver's own unfinished uploads) never go on a list or folder page.
    private fun listed(f: File) = !f.name.startsWith('.') && '\n' !in f.path

    private fun servable(f: File) = f.isFile && listed(f) && onDrive(f)

    private fun playable(f: File) = isMedia(f.name) && servable(f)

    private fun resolve(path: String): File? = (fs.resolve(path) as? Node.Item)?.file?.absoluteFile?.normalize()

    /** Stores a new link valid for [days] (0 = for ever) that [make] builds from its token, creation and expiry times. */
    @Synchronized
    private fun add(days: Int, what: String, make: (token: String, created: Long, expires: Long) -> Share): Share? {
        if (days < 0 || days > MAX_DAYS) return null
        val t = now()
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val share = make(token, t, if (days > 0) t + days * DAY_MS else 0L)
        all()[token] = share
        persist()
        log("share link created for $what" + if (days > 0) " ($days days)" else "")
        return share
    }

    /** Makes a link for the file at virtual [path], valid for [days] (0 = for ever); null when that is not a file. */
    fun create(path: String, days: Int): Share? = resolve(path)?.let { createForFile(it, days) }

    /** The same for a real path on a connected drive ("/storage/1A2B-3C4D/a.zip"). */
    fun createForFile(file: File, days: Int): Share? {
        val f = file.absoluteFile.normalize()
        if (!f.isFile || FileOps.isHidden(f.name) || !onDrive(f)) return null
        return add(days, f.name) { token, t, exp -> Share(token, f.path, t, exp, 0) }
    }

    /** A live link to the videos and music directly in the folder at virtual [path]; null when that is not a folder on a drive. */
    fun createFolder(path: String, days: Int): Share? = resolve(path)?.let { createForFolder(it, days) }

    /** The same for a real folder path. */
    fun createForFolder(dir: File, days: Int): Share? {
        val d = dir.absoluteFile.normalize()
        if (!d.isDirectory || FileOps.isHidden(d.name) || !onDrive(d)) return null
        return add(days, "folder ${d.name}") { token, t, exp -> Share(token, d.path, t, exp, 0, kind = Kind.FOLDER) }
    }

    /**
     * A fixed list of the videos and music among the files at virtual [paths]; anything else is left out.
     * Null when none of them plays or there are more than [MAX_ITEMS].
     */
    fun createList(paths: List<String>, title: String, days: Int): Share? {
        val files = paths.mapNotNull(::resolve).filter(::playable).distinct()
        if (files.isEmpty() || files.size > MAX_ITEMS) return null
        val audio = files.count { Mime.of(it.name).startsWith("audio/") }
        val noun = when (audio) {
            0 -> "video"
            files.size -> "song"
            else -> "file"
        } + if (files.size == 1) "" else "s"
        val name = title.replace(Regex("\\s+"), " ").trim().take(MAX_TITLE).ifEmpty { "${files.size} $noun" }
        return add(days, "\"$name\" (${files.size} files)") { token, t, exp ->
            Share(token, "", t, exp, 0, kind = Kind.LIST, items = files.map { it.path }, title = name)
        }
    }

    /** Every link that has not expired; expired ones are dropped for good. */
    @Synchronized
    fun list(): List<Share> {
        val gone = all().values.filter(::expired).map { it.token }
        if (gone.isNotEmpty()) {
            all().keys.removeAll(gone.toSet())
            persist()
            notes.drop(gone)
        }
        return all().values.toList()
    }

    /** True while [token] is a link that works. */
    fun has(token: String) = find(token) != null

    /**
     * Where the owner writes about link [token]: a file link's file (true: description and comments), or a list or
     * folder link's own intro (false: a description only). Null when there is no such link.
     */
    fun noteKey(token: String): Pair<String, Boolean>? = find(token)?.let { s ->
        if (s.kind == Kind.FILE) Notes.fileKey(File(s.file)) to true else s.token to false
    }

    /** How many comments the link's videos and songs have. */
    fun commentsOf(share: Share): Int = when (share.kind) {
        Kind.FILE -> notes.of(Notes.fileKey(File(share.file))).comments.size
        else -> itemsOf(share).sumOf { notes.of(Notes.fileKey(it.second)).comments.size }
    }

    @Synchronized
    fun delete(token: String): Boolean {
        val removed = all().remove(token) ?: return false
        persist()
        notes.drop(listOf(token))
        log("share link deleted for ${titleOf(removed)}")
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
    fun fileOf(share: Share): File? = File(share.file).takeIf { share.kind == Kind.FILE && it.isFile && onDrive(it) }

    /** A folder link's folder, while it still exists on a connected drive. */
    fun folderOf(share: Share): File? = File(share.file).takeIf { share.kind == Kind.FOLDER && it.isDirectory && onDrive(it) }

    /** Where the shared file or folder is in the web page ("/USB drive/a.zip"); null for a list, or when its drive is not connected. */
    fun pathOf(share: Share): String? {
        if (share.kind == Kind.LIST) return null
        val f = File(share.file).absoluteFile.normalize()
        val drive = fs.drives().firstOrNull { FileOps.isInside(f, it.root) } ?: return null
        val rel = f.path.removePrefix(drive.root.absoluteFile.normalize().path).trim(File.separatorChar).replace(File.separatorChar, '/')
        return "/" + drive.name + if (rel.isEmpty()) "" else "/$rel"
    }

    /** The name people see: the file's, the folder's (as the web page names it) or the list's title. */
    fun titleOf(share: Share): String = when (share.kind) {
        Kind.FILE -> File(share.file).name
        Kind.FOLDER -> pathOf(share)?.substringAfterLast('/') ?: File(share.file).name
        Kind.LIST -> share.title
    }

    /** What a list or folder link offers now: each item's path under the link ("2/a.mp4" or "a.mp4") with its file. */
    fun itemsOf(share: Share): List<Pair<String, File>> = when (share.kind) {
        Kind.FILE -> emptyList()
        Kind.LIST -> share.items.mapIndexedNotNull { i, p -> File(p).takeIf(::playable)?.let { "$i/" + Http.encodePath(it.name) to it } }
        Kind.FOLDER -> folderOf(share)?.listFiles().orEmpty().filter(::playable)
            .sortedBy { it.name.lowercase(Locale.ROOT) }.map { Http.encodePath(it.name) to it }
    }

    fun infoOf(share: Share): Info {
        if (share.kind == Kind.FILE) {
            val f = fileOf(share)
            return Info(titleOf(share), pathOf(share), f?.length() ?: 0, 1, f == null, isMedia(share.file))
        }
        val items = itemsOf(share)
        val missing = if (share.kind == Kind.FOLDER) folderOf(share) == null else items.isEmpty()
        return Info(titleOf(share), pathOf(share), items.sumOf { it.second.length() }, items.size, missing, true)
    }

    /** One item of a list ("2" or "2/name") or folder ("name") link: only its videos and music. */
    private fun itemOf(share: Share, sub: String): File? = when (share.kind) {
        Kind.FILE -> null
        Kind.LIST -> sub.substringBefore('/').toIntOrNull()?.let { share.items.getOrNull(it) }?.let(::File)?.takeIf(::playable)
        Kind.FOLDER -> folderOf(share)?.let { dir -> File(dir, sub).absoluteFile.normalize().takeIf { it.parentFile == dir && playable(it) } }
    }

    /**
     * The public route: [rest] is what follows "/s/": the token, then optionally a file name, or an item of a list or folder.
     * For a video or music file a browser opening the link gets a watch page, and "?play" streams the file inline;
     * "?dl=1", HEAD and download apps (no text/html in Accept) get the plain download, as does every other file.
     * A list or folder link opens a page that plays its items one after the other.
     * Pages carry the link's description and comments; POST "?comment" adds one from [client] (the visitor's address).
     */
    fun serve(req: Request, rest: String, client: String = req.remote): Response {
        val token = rest.substringBefore('/')
        if (token == ASSETS) return sendAsset(req, rest.substringAfter('/', ""))
        val share = find(token) ?: return notFound()
        val sub = rest.substringAfter('/', "")
        // What the request is about: a file link's file or one item of a list or folder; null for a list or folder page.
        val item = when {
            share.kind == Kind.FILE -> fileOf(share) ?: return notFound()
            sub.isNotEmpty() -> itemOf(share, sub) ?: return notFound()
            else -> null
        }
        if (req.method == "POST" && req.query.containsKey("comment")) {
            return if (item != null && isMedia(item.name)) postComment(req, item, client) else notFound()
        }
        if (req.method != "GET" && req.method != "HEAD") return Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD, POST")
        if (item != null) {
            // A list or folder page loads each item's description and comments when it plays it.
            if (req.query.containsKey("notes") && isMedia(item.name)) {
                return Response.json(200, SharePages.notesJson(notes.of(Notes.fileKey(item)))).header("Cache-Control", "no-store")
            }
            return serveFile(req, share, item)
        }
        if (share.kind == Kind.FOLDER && folderOf(share) == null) return notFound()
        // The page's links are relative to "/s/<token>/".
        if (!rest.endsWith('/')) return Response.redirect(PREFIX + token + "/").header("Cache-Control", "no-store")
        if (req.method == "GET") counted(share.token, play = true)
        return SharePages.collection(titleOf(share), itemsOf(share), notes.of(share.token).description)
    }

    /** PrivaTube's player script: the same for every page, so browsers keep it; gzipped when they take that. */
    private fun sendAsset(req: Request, name: String): Response {
        if (req.method != "GET" && req.method != "HEAD") return Response.text(405, "method not allowed\n").header("Allow", "GET, HEAD")
        val file = SharePages.ASSETS[name] ?: return notFound()
        // ".gzip", not ".gz": Android's build takes "x.gz" in the assets for a second copy of "x" and refuses both.
        val zipped = if (req.header("accept-encoding").orEmpty().contains("gzip")) asset("$file.gzip") else null
        val body = zipped ?: asset(file) ?: return notFound()
        return Response(200, Response.Body.Bytes(body))
            .header("Content-Type", "text/javascript; charset=utf-8")
            .header("Cache-Control", "public, max-age=31536000, immutable")
            .header("X-Content-Type-Options", "nosniff")
            .header("Vary", "Accept-Encoding")
            .apply { if (zipped != null) header("Content-Encoding", "gzip") }
    }

    /** A visitor's comment on video or song [f], from a form (back to the page) or from the page's script (JSON). */
    private fun postComment(req: Request, f: File, client: String): Response {
        val form = Http.parseQuery(req.bodyText(COMMENT_BODY_MAX))
        val result = notes.comment(Notes.fileKey(f), client, form["name"].orEmpty(), form["text"].orEmpty())
        if (result is Notes.Result.Added) log("comment on ${f.name} from $client")
        if (!req.header("accept").orEmpty().contains("application/json")) {
            return Response(303).header("Location", Http.encodePath(req.path) + "#comments").header("Cache-Control", "no-store")
        }
        return when (result) {
            is Notes.Result.Added -> Response.json(201, SharePages.commentJson(result.comment))
            Notes.Result.Off -> Response.json(403, "{\"error\":\"Comments are off for this link.\"}")
            Notes.Result.Empty -> Response.json(400, "{\"error\":\"Write something first.\"}")
            Notes.Result.TooFast -> Response.json(429, "{\"error\":\"Too many comments. Wait a minute.\"}")
        }.header("Cache-Control", "no-store")
    }

    private fun serveFile(req: Request, share: Share, f: File): Response {
        val type = Mime.of(f.name)
        val media = isMedia(f.name) && !req.query.containsKey("dl")
        if (media && opensAsPage(req)) {
            counted(share.token, play = true)
            return SharePages.watch(f, type, notes.of(Notes.fileKey(f)))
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

        /** "/s/_/…": PrivaTube's own files; a link token is hex, so it can never be "_". */
        const val ASSETS = "_"

        /** The link's path on this server: "/s/<token>/<file name>", or "/s/<token>/" for a list or folder. */
        fun urlOf(share: Share) =
            PREFIX + share.token + "/" + if (share.kind == Kind.FILE) Http.encodePath(File(share.file).name) else ""

        /** Videos and music: what plays in the browser. */
        fun isMedia(name: String) = Mime.of(name).let { it.startsWith("video/") || it.startsWith("audio/") }

        const val MAX_DAYS = 3650
        const val MAX_ITEMS = 500
        private const val COMMENT_BODY_MAX = 8 * 1024
        private const val MAX_TITLE = 100
        private const val TOKEN_BYTES = 16
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
