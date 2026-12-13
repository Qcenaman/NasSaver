package com.qcenaman.nassaver.core.share

import java.io.File
import java.security.SecureRandom

/**
 * What goes under PrivaTube's player: the owner's description, and the comments visitors leave.
 * Each video or song has its own, under [fileKey]; a list or folder link can have an intro text, under its token.
 * Kept in [store] (one line per field, tabs and newlines escaped).
 */
class Notes(private val store: Shares.Store, private val now: () -> Long = System::currentTimeMillis) {
    /** [ip] is the visitor's full address: only the owner sees it; [name] is empty when they gave none. */
    data class Comment(val id: String, val time: Long, val ip: String, val name: String, val text: String) {
        /** What visitors see as the author: the name, or the IP with its last part hidden. */
        val shown get() = name.ifBlank { maskIp(ip) }
    }

    data class Note(val description: String = "", val commentsOn: Boolean = true, val comments: List<Comment> = emptyList()) {
        fun encode(): String = buildString {
            if (description.isNotEmpty()) append("d\t").append(esc(description)).append('\n')
            if (!commentsOn) append("off\n")
            comments.forEach { c ->
                append("c\t").append(c.id).append('\t').append(c.time).append('\t').append(esc(c.ip)).append('\t')
                    .append(esc(c.name)).append('\t').append(esc(c.text)).append('\n')
            }
        }

        companion object {
            fun decode(s: String): Note = s.lines().fold(Note()) { n, line ->
                val f = line.split('\t')
                when {
                    f[0] == "d" && f.size == 2 -> n.copy(description = unesc(f[1]))
                    f[0] == "off" -> n.copy(commentsOn = false)
                    f[0] == "c" && f.size == COMMENT_FIELDS -> f[2].toLongOrNull()?.let { t ->
                        n.copy(comments = n.comments + Comment(f[1], t, unesc(f[3]), unesc(f[4]), unesc(f[5])))
                    } ?: n
                    else -> n
                }
            }
        }
    }

    sealed class Result {
        class Added(val comment: Comment) : Result()
        object Off : Result()
        object Empty : Result()
        object TooFast : Result()
    }

    private val random = SecureRandom()
    private var cache: MutableMap<String, Note>? = null
    private val recent = HashMap<String, MutableList<Long>>()

    private fun all(): MutableMap<String, Note> = cache ?: HashMap<String, Note>().also { m ->
        store.load().forEach { (token, v) -> m[token] = Note.decode(v) }
        cache = m
    }

    private fun persist() = store.save(all().filterValues { it != Note() }.mapValues { it.value.encode() })

    @Synchronized
    fun of(token: String): Note = all()[token] ?: Note()

    @Synchronized
    fun describe(token: String, text: String): Note {
        val n = of(token).copy(description = clean(text, keepLines = true).take(MAX_DESCRIPTION))
        all()[token] = n
        persist()
        return n
    }

    @Synchronized
    fun setCommentsOn(token: String, on: Boolean): Note {
        val n = of(token).copy(commentsOn = on)
        all()[token] = n
        persist()
        return n
    }

    /** A visitor's comment from [ip]: at most [PER_MINUTE] a minute from one address, and only while comments are on. */
    @Synchronized
    fun comment(token: String, ip: String, name: String, text: String): Result {
        val n = of(token)
        val body = clean(text, keepLines = true).take(MAX_TEXT)
        val t = now()
        val times = recent.getOrPut(ip) { mutableListOf() }.apply { removeAll { it <= t - MINUTE_MS } }
        val c = Comment(newId(), t, ip, clean(name, keepLines = false).take(MAX_NAME), body)
        return when {
            !n.commentsOn -> Result.Off
            body.isEmpty() -> Result.Empty
            times.size >= PER_MINUTE -> Result.TooFast
            else -> {
                times += t
                all()[token] = n.copy(comments = (n.comments + c).takeLast(MAX_COMMENTS))
                persist()
                Result.Added(c)
            }
        }
    }

    @Synchronized
    fun deleteComment(token: String, id: String): Boolean {
        val n = of(token)
        val left = n.comments.filterNot { it.id == id }
        if (left.size == n.comments.size) return false
        all()[token] = n.copy(comments = left)
        persist()
        return true
    }

    /** Forgets what belonged to links that are gone. */
    @Synchronized
    fun drop(tokens: Collection<String>) {
        if (all().keys.removeAll(tokens.toSet())) persist()
    }

    /**
     * A file or folder was moved to [to], or deleted ([to] null): what its files had follows them, or is forgotten.
     * A folder carries everything inside it.
     */
    @Synchronized
    fun moved(from: File, to: File?) {
        val a = fileKey(from)
        val m = all()
        val hits = m.keys.filter { it == a || it.startsWith(a + File.separator) }
        if (hits.isEmpty()) return
        hits.forEach { k ->
            val n = m.remove(k) ?: return@forEach
            if (to != null) fileKey(to).plus(k.removePrefix(a)).let { dest -> m[dest] = merge(m[dest], n) }
        }
        persist()
    }

    /**
     * Before 0.13.0 a description and comments belonged to a link: those of a file link now go to its file
     * ([fileOf] gives a link token's file, null for list and folder links, which keep theirs as their intro).
     */
    @Synchronized
    fun adopt(fileOf: (String) -> File?) {
        val m = all()
        val old = m.keys.filter { !it.startsWith(FILE) }.sorted().mapNotNull { t -> fileOf(t)?.let { t to it } }
        if (old.isEmpty()) return
        old.forEach { (t, f) -> m.remove(t)?.let { n -> fileKey(f).let { k -> m[k] = merge(m[k], n) } } }
        persist()
    }

    /** Two links to the same file: both descriptions (when they differ) and all comments, oldest first. */
    private fun merge(a: Note?, b: Note): Note {
        if (a == null) return b
        val desc = listOf(a.description, b.description).filter { it.isNotEmpty() }.distinct().joinToString("\n\n").take(MAX_DESCRIPTION)
        val comments = (a.comments + b.comments).distinctBy { it.id }.sortedBy { it.time }.takeLast(MAX_COMMENTS)
        return Note(desc, a.commentsOn && b.commentsOn, comments)
    }

    private fun newId() = ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    /** In-memory notes, for tests and for a server without a place to keep them. */
    class Memory : Shares.Store {
        @Volatile var saved: Map<String, String> = emptyMap()
        override fun load() = saved
        override fun save(shares: Map<String, String>) { saved = shares }
    }

    companion object {
        private const val FILE = "f:"

        /** Where a video's or song's own description and comments are kept: its real path. */
        fun fileKey(f: File): String = FILE + f.absoluteFile.normalize().path

        const val MAX_DESCRIPTION = 5000
        const val MAX_TEXT = 1000
        const val MAX_NAME = 40
        const val MAX_COMMENTS = 500
        const val PER_MINUTE = 5
        private const val MINUTE_MS = 60_000L
        private const val ID_BYTES = 6
        private const val COMMENT_FIELDS = 6

        /** "203.0.113.42" becomes "203.0.113.x"; an IPv6 address keeps its first three groups. */
        fun maskIp(ip: String): String = when {
            ip.count { it == '.' } == 3 -> ip.substringBeforeLast('.') + ".x"
            ':' in ip -> ip.split(':').take(3).joinToString(":") + ":x"
            else -> "visitor"
        }

        /** No control characters; newlines only where [keepLines]. */
        private fun clean(s: String, keepLines: Boolean): String = s.replace("\r\n", "\n")
            .map { if (it == '\n' && keepLines) it else if (it.code < 32 || it.code == 127) ' ' else it }
            .joinToString("").trim()

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private fun unesc(s: String): String = buildString {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    append(
                        when (s[i + 1]) {
                            't' -> '\t'
                            'n' -> '\n'
                            else -> s[i + 1]
                        },
                    )
                    i += 2
                } else {
                    append(c)
                    i++
                }
            }
        }
    }
}
