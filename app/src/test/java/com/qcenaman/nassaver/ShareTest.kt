package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.fs.Drive
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.share.Shares
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ShareTest {
    @get:Rule val tmp = TemporaryFolder()

    private val page = mapOf("X-NasSaver" to "1")

    /** What a browser sends when it opens a link. */
    private val browser = mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")

    private fun field(json: String, name: String) = Regex("\"$name\":\"?([^\",}]*)").find(json)!!.groupValues[1]

    /** Makes a link through the API and returns its JSON. */
    private fun TestServer.link(path: String, days: Int = 0): String {
        val r = req("POST", "/api/shares?path=$path&days=$days", headers = page)
        assertEquals(r.text, 201, r.status)
        return r.text
    }

    @Test fun linkDownloadsTheFileWithoutLogin() = TestServer(tmp.root).use { s ->
        File(s.driveA, "apps").mkdirs()
        File(s.driveA, "apps/api chat.exe").writeText("binary")
        val json = s.link("/Drive%20A/apps/api%20chat.exe")
        val token = field(json, "token")
        assertEquals(32, token.length)
        assertEquals("/s/$token/api%20chat.exe", field(json, "url"))

        val r = s.req("GET", field(json, "url"), login = false)
        assertEquals(200, r.status)
        assertEquals("binary", r.text)
        assertEquals("attachment; filename*=UTF-8''api%20chat.exe", r.header("content-disposition"))
        assertEquals("application/octet-stream", r.header("content-type"))
        // The token alone works too, and so does whatever name follows it.
        assertEquals("binary", s.req("GET", "/s/$token", login = false).text)
        assertEquals("binary", s.req("GET", "/s/$token/other.name", login = false).text)
    }

    @Test fun headSendsNoBodyAndDoesNotCount() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.bin").writeText("12345")
        val token = field(s.link("/Drive%20A/a.bin"), "token")
        val head = s.req("HEAD", "/s/$token", login = false)
        assertEquals(200, head.status)
        assertEquals("5", head.header("content-length"))
        assertEquals(0, head.body.size)
        assertEquals("0", field(s.req("GET", "/api/shares").text, "downloads"))
    }

    @Test fun downloadsAreCountedOnceAndRangesWork() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.bin").writeText("0123456789")
        val token = field(s.link("/Drive%20A/a.bin"), "token")
        s.req("GET", "/s/$token", login = false)
        val part = s.req("GET", "/s/$token", headers = mapOf("Range" to "bytes=4-6"), login = false)
        assertEquals(206, part.status)
        assertEquals("456", part.text)
        assertEquals("bytes 4-6/10", part.header("content-range"))
        assertEquals(416, s.req("GET", "/s/$token", headers = mapOf("Range" to "bytes=50-"), login = false).status)
        val list = s.req("GET", "/api/shares").text
        assertEquals("1", field(list, "downloads"))
        assertEquals("/Drive A/a.bin", field(list, "path"))
        assertEquals("10", field(list, "size"))
    }

    @Test fun nothingElseOpensWithoutLogin() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.bin").writeText("shared")
        File(s.driveA, "secret.txt").writeText("private")
        val token = field(s.link("/Drive%20A/a.bin"), "token")
        assertEquals(404, s.req("GET", "/s/" + "0".repeat(32), login = false).status)
        assertEquals(404, s.req("GET", "/s/", login = false).status)
        assertEquals(404, s.req("GET", "/s/${token.dropLast(1)}", login = false).status)
        assertEquals("shared", s.req("GET", "/s/$token/../secret.txt", login = false).text)
        assertEquals("shared", s.req("GET", "/s/$token/%2e%2e/secret.txt", login = false).text)
        assertEquals(405, s.req("PUT", "/s/$token", "x".toByteArray(), login = false).status)
        assertEquals(405, s.req("DELETE", "/s/$token", login = false).status)
        assertEquals("shared", File(s.driveA, "a.bin").readText())
        for (path in listOf("/", "/dav/Drive%20A/secret.txt", "/dav/Drive%20A/a.bin", "/api/shares", "/api/list?path=/", "/status")) {
            assertEquals(path, 401, s.req("GET", path, login = false).status)
        }
        assertEquals(401, s.req("POST", "/api/shares?path=/Drive%20A/secret.txt", headers = page, login = false).status)
        assertEquals(401, s.req("DELETE", "/api/shares?token=$token", headers = page, login = false).status)
    }

    @Test fun shareOnlyListenerServesLinksAndNothingElse() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.bin").writeText("shared")
        val token = field(s.link("/Drive%20A/a.bin"), "token")
        assertEquals("shared", s.req("GET", "/s/$token/a.bin", login = false, port = s.publicPort).text)
        // Even the right login gets nothing else there.
        for (path in listOf("/", "/health", "/status", "/setup", "/dav/Drive%20A/a.bin", "/api/shares", "/api/list?path=/")) {
            assertEquals(path, 404, s.req("GET", path, port = s.publicPort).status)
        }
        assertEquals(404, s.req("PROPFIND", "/", port = s.publicPort).status)
        assertEquals(404, s.req("POST", "/api/shares?path=/Drive%20A/a.bin", headers = page, port = s.publicPort).status)
        assertEquals(404, s.req("PUT", "/dav/Drive%20A/new.txt", "x".toByteArray(), port = s.publicPort).status)
        assertFalse(File(s.driveA, "new.txt").exists())
    }

    @Test fun unknownLinkIs404BeforeALoginExists() = TestServer(tmp.root, withLogin = false).use { s ->
        assertEquals(404, s.req("GET", "/s/" + "a".repeat(32), login = false).status)
        assertEquals(503, s.req("GET", "/api/shares", login = false).status)
    }

    @Test fun makingAndDeletingLinksNeedsThePageHeaderAndAFile() = TestServer(tmp.root).use { s ->
        File(s.driveA, "dir").mkdirs()
        File(s.driveA, "a.bin").writeText("x")
        assertEquals(403, s.req("POST", "/api/shares?path=/Drive%20A/a.bin").status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A/dir", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A/missing.bin", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A/../a.bin", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A/a.bin&days=-1", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?path=/Drive%20A/a.bin&days=x", headers = page).status)
        assertEquals("{\"public\":null,\"shares\":[]}", s.req("GET", "/api/shares").text)

        val first = field(s.link("/Drive%20A/a.bin"), "token")
        val second = field(s.link("/Drive%20A/a.bin"), "token")
        assertNotEquals(first, second)
        assertEquals(403, s.req("DELETE", "/api/shares?token=$first").status)
        assertEquals(200, s.req("DELETE", "/api/shares?token=$first", headers = page).status)
        assertEquals(404, s.req("DELETE", "/api/shares?token=$first", headers = page).status)
        assertEquals(404, s.req("GET", "/s/$first", login = false).status)
        assertEquals("x", s.req("GET", "/s/$second", login = false).text)
        assertTrue(File(s.driveA, "a.bin").exists())
    }

    @Test fun browserOpeningAVideoLinkGetsAWatchPage() = TestServer(tmp.root).use { s ->
        File(s.driveA, "film & 'cut'.mp4").writeText("0123456789")
        val url = field(s.link("/Drive%20A/film%20%26%20%27cut%27.mp4"), "url")
        val r = s.req("GET", url, headers = browser, login = false)
        assertEquals(200, r.status)
        assertEquals("text/html; charset=utf-8", r.header("content-type"))
        assertTrue(r.text.contains("<video"))
        assertTrue(r.text.contains("<h1>film &amp; &#39;cut&#39;.mp4</h1>"))
        assertFalse(r.text.contains("'cut'"))
        assertEquals("nosniff", r.header("x-content-type-options"))
        assertEquals("noindex", r.header("x-robots-tag"))
        assertEquals("private, no-store", r.header("cache-control"))
        assertNull(r.header("content-disposition"))
        // The page points at its own link only.
        val refs = Regex("(?:src|href)=\"([^\"]*)\"").findAll(r.text).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("?play", "?dl=1"), refs)
        // It keeps playing in the background and answers the phone's media controls.
        assertTrue(r.text.contains("navigator.mediaSession") && r.text.contains("keep(()=>m"))
        // Music gets an audio player.
        File(s.driveA, "song.mp3").writeText("x")
        val song = s.req("GET", field(s.link("/Drive%20A/song.mp3"), "url"), headers = browser, login = false)
        assertTrue(song.text.contains("<audio"))
        assertFalse(song.text.contains("<video"))
    }

    @Test fun playStreamsTheVideoInlineWithRanges() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.mp4").writeText("0123456789")
        val token = field(s.link("/Drive%20A/a.mp4"), "token")
        val r = s.req("GET", "/s/$token/a.mp4?play", headers = browser, login = false)
        assertEquals(200, r.status)
        assertEquals("video/mp4", r.header("content-type"))
        assertEquals("inline; filename*=UTF-8''a.mp4", r.header("content-disposition"))
        assertEquals("0123456789", r.text)
        val part = s.req("GET", "/s/$token/a.mp4?play", headers = mapOf("Range" to "bytes=2-4", "Accept" to "*/*"), login = false)
        assertEquals(206, part.status)
        assertEquals("234", part.text)
        assertEquals("video/mp4", part.header("content-type"))
        assertEquals("bytes 2-4/10", part.header("content-range"))
        assertEquals("bytes", part.header("accept-ranges"))
    }

    @Test fun downloadAppsHeadAndDlStillDownloadAVideo() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.mp4").writeText("0123456789")
        val token = field(s.link("/Drive%20A/a.mp4"), "token")
        for ((path, headers) in listOf(
            "/s/$token/a.mp4?dl=1" to browser,
            "/s/$token/a.mp4?play&dl=1" to browser,
            "/s/$token/a.mp4" to mapOf("Accept" to "*/*"),
            "/s/$token/a.mp4" to emptyMap(),
        )) {
            val r = s.req("GET", path, headers = headers, login = false)
            assertEquals(path, 200, r.status)
            assertEquals(path, "application/octet-stream", r.header("content-type"))
            assertEquals(path, "attachment; filename*=UTF-8''a.mp4", r.header("content-disposition"))
            assertEquals(path, "0123456789", r.text)
        }
        val head = s.req("HEAD", "/s/$token/a.mp4", headers = browser, login = false)
        assertEquals(200, head.status)
        assertEquals("application/octet-stream", head.header("content-type"))
        assertEquals("attachment; filename*=UTF-8''a.mp4", head.header("content-disposition"))
        assertEquals("10", head.header("content-length"))
        assertEquals(0, head.body.size)
        // A browser resuming with a Range gets the file, not the page.
        val part = s.req("GET", "/s/$token/a.mp4", headers = browser + ("Range" to "bytes=8-"), login = false)
        assertEquals(206, part.status)
        assertEquals("89", part.text)
    }

    @Test fun otherFilesDownloadEvenInABrowser() = TestServer(tmp.root).use { s ->
        File(s.driveA, "api chat.exe").writeText("binary")
        val token = field(s.link("/Drive%20A/api%20chat.exe"), "token")
        for (path in listOf("/s/$token/api%20chat.exe", "/s/$token/api%20chat.exe?play")) {
            val r = s.req("GET", path, headers = browser, login = false)
            assertEquals(path, 200, r.status)
            assertEquals(path, "application/octet-stream", r.header("content-type"))
            assertEquals(path, "attachment; filename*=UTF-8''api%20chat.exe", r.header("content-disposition"))
            assertEquals(path, "binary", r.text)
        }
    }

    @Test fun pageViewsCountAsPlaysAndNotAsDownloads() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.mp4").writeText("0123456789")
        val token = field(s.link("/Drive%20A/a.mp4"), "token")
        s.req("GET", "/s/$token/a.mp4", headers = browser, login = false)
        s.req("GET", "/s/$token/a.mp4", headers = browser, login = false)
        s.req("GET", "/s/$token/a.mp4?play", headers = mapOf("Accept" to "*/*"), login = false)
        s.req("GET", "/s/$token/a.mp4?play", headers = mapOf("Range" to "bytes=0-"), login = false)
        s.req("GET", "/s/$token/a.mp4?play", headers = mapOf("Range" to "bytes=5-"), login = false)
        var list = s.req("GET", "/api/shares").text
        assertEquals("0", field(list, "downloads"))
        assertEquals("2", field(list, "plays"))
        assertEquals("true", field(list, "media"))
        s.req("GET", "/s/$token/a.mp4?dl=1", headers = browser, login = false)
        s.req("GET", "/s/$token/a.mp4", login = false)
        list = s.req("GET", "/api/shares").text
        assertEquals("2", field(list, "downloads"))
        assertEquals("2", field(list, "plays"))
        assertEquals("2,2", s.shareStore.saved.getValue(token).split('|')[2])
    }

    @Test fun countsSurviveARestartAndOldLinksStillLoad() {
        val root = tmp.newFolder("drive")
        val file = File(root, "a.mp4").apply { writeText("x") }
        val store = TestServer.MemoryShares()
        // Saved by 0.8.x: no plays.
        store.saved = mapOf("a".repeat(32) to "1|0|5|${file.absolutePath}", "b".repeat(32) to "1|0|3,7|${file.absolutePath}")
        val shares = Shares(VirtualFs({ listOf(Drive("USB", root)) }, cacheMs = 0), store)
        val (old, new) = shares.list().sortedBy { it.token }
        assertEquals(5 to 0, old.downloads to old.plays)
        assertEquals(3 to 7, new.downloads to new.plays)
        assertEquals("1|0|5|${file.absolutePath}", old.encode())
        assertEquals("1|0|3,7|${file.absolutePath}", new.encode())
        assertNull(Shares.Share.decode("c", "1|0|3,x|${file.absolutePath}"))
    }

    @Test fun folderLinkShowsItsVideosAndMusicLive() = TestServer(tmp.root).use { s ->
        val dir = File(s.driveA, "Films").apply { mkdirs() }
        File(dir, "b.mp4").writeText("bbbb")
        File(dir, "a song.mp3").writeText("aa")
        File(dir, "notes.txt").writeText("private")
        File(dir, ".secret.mp4").writeText("private")
        File(dir, "sub").mkdirs()
        File(dir, "sub/c.mp4").writeText("private")
        File(s.driveA, "outside.mp4").writeText("private")
        val made = s.req("POST", "/api/shares?kind=folder&path=/Drive%20A/Films&days=0", headers = page)
        assertEquals(made.text, 201, made.status)
        val token = field(made.text, "token")
        assertEquals("/s/$token/", field(made.text, "url"))
        assertEquals("folder", field(made.text, "kind"))
        assertEquals("2", field(made.text, "count"))
        // Without the slash it redirects, so the page's relative links work.
        val bare = s.req("GET", "/s/$token", headers = browser, login = false)
        assertEquals(302, bare.status)
        assertEquals("/s/$token/", bare.header("location"))
        val pg = s.req("GET", "/s/$token/", headers = browser, login = false)
        assertEquals(200, pg.status)
        assertEquals("private, no-store", pg.header("cache-control"))
        assertTrue(pg.text.contains("<h1>Films</h1>"))
        val refs = Regex("href=\"([^\"]*)\"").findAll(pg.text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("a%20song.mp3?dl=1", "a%20song.mp3", "b.mp4"), refs)
        assertFalse(pg.text.contains("private") || pg.text.contains("notes.txt") || pg.text.contains("c.mp4"))
        // Items play and download; other files, hidden ones, subfolders and anything outside stay private.
        val play = s.req("GET", "/s/$token/b.mp4?play", headers = mapOf("Range" to "bytes=1-2"), login = false)
        assertEquals(206, play.status)
        assertEquals("bb", play.text)
        assertEquals("video/mp4", play.header("content-type"))
        assertEquals("aa", s.req("GET", "/s/$token/a%20song.mp3?dl=1", login = false).text)
        for (path in listOf("notes.txt", ".secret.mp4", "sub", "sub/c.mp4", "..%2Foutside.mp4", "../outside.mp4", "missing.mp4")) {
            assertEquals(path, 404, s.req("GET", "/s/$token/$path", login = false).status)
        }
        // A video added later shows up.
        File(dir, "c new.webm").writeText("n")
        assertTrue(s.req("GET", "/s/$token/", headers = browser, login = false).text.contains("href=\"c%20new.webm\""))
        val list = s.req("GET", "/api/shares").text
        assertEquals("3", field(list, "count"))
        assertEquals("/Drive A/Films", field(list, "path"))
        assertEquals("1", field(list, "downloads"))
        assertEquals("2", field(list, "plays"))
        // Only a folder on a drive gets a folder link.
        assertEquals(400, s.req("POST", "/api/shares?kind=folder&path=/Drive%20A/Films/b.mp4", headers = page).status)
        assertEquals(400, s.req("POST", "/api/shares?kind=folder&path=/", headers = page).status)
        dir.deleteRecursively()
        assertEquals(404, s.req("GET", "/s/$token/", headers = browser, login = false).status)
    }

    @Test fun listLinkPlaysThePickedVideosAndMusic() = TestServer(tmp.root).use { s ->
        File(s.driveA, "x").mkdirs()
        File(s.driveA, "x/one.mp4").writeText("111")
        File(s.driveA, "two.mp3").writeText("22")
        File(s.driveA, "x/notes.txt").writeText("private")
        val body = "/Drive A/x/one.mp4\n/Drive A/x/notes.txt\n/Drive A/two.mp3\n/Drive A/none.mp4\n".toByteArray()
        val made = s.req("POST", "/api/shares?kind=list&days=7&title=Our%20%3Choliday%3E", body, headers = page)
        assertEquals(made.text, 201, made.status)
        assertEquals("list", field(made.text, "kind"))
        assertEquals("2", field(made.text, "count"))
        assertEquals("Our <holiday>", field(made.text, "name"))
        val token = field(made.text, "token")
        val pg = s.req("GET", "/s/$token/", headers = browser, login = false)
        assertTrue(pg.text.contains("<h1>Our &lt;holiday&gt;</h1>"))
        assertFalse(pg.text.contains("notes.txt"))
        val refs = Regex("href=\"([^\"]*)\"").findAll(pg.text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("0/one.mp4?dl=1", "0/one.mp4", "1/two.mp3"), refs)
        assertEquals("111", s.req("GET", "/s/$token/0/one.mp4?play", login = false).text)
        assertEquals("audio/mpeg", s.req("GET", "/s/$token/1/two.mp3?play", login = false).header("content-type"))
        // An item opened in a browser gets its own watch page.
        assertTrue(s.req("GET", "/s/$token/0/one.mp4", headers = browser, login = false).text.contains("<video"))
        for (path in listOf("2/x.mp4", "-1", "x")) {
            assertEquals(path, 404, s.req("GET", "/s/$token/$path", login = false).status)
        }
        // Only the number counts: whatever follows it still gets that item, never another file.
        assertEquals("111", s.req("GET", "/s/$token/0/../../x/notes.txt", login = false).text)
        // A picked file that is deleted drops out; the rest keeps working.
        File(s.driveA, "x/one.mp4").delete()
        assertEquals(404, s.req("GET", "/s/$token/0/one.mp4", login = false).status)
        assertEquals("22", s.req("GET", "/s/$token/1/two.mp3", login = false).text)
        assertEquals("1", field(s.req("GET", "/api/shares").text, "count"))
        // Nothing that plays, no link.
        val none = s.req("POST", "/api/shares?kind=list", "/Drive A/x/notes.txt".toByteArray(), headers = page)
        assertEquals(400, none.status)
    }

    @Test fun listAndFolderLinksSurviveARestart() {
        val root = tmp.newFolder("drive")
        File(root, "Films").mkdirs()
        File(root, "Films/a.mp4").writeText("x")
        File(root, "b.mp3").writeText("y")
        val store = TestServer.MemoryShares()
        val fs = VirtualFs({ listOf(Drive("USB", root)) }, cacheMs = 0)
        val shares = Shares(fs, store)
        val folder = shares.createFolder("/USB/Films", 0)!!
        val list = shares.createList(listOf("/USB/Films/a.mp4", "/USB/b.mp3"), "Mix | 1", 3)!!
        assertNull(shares.createFolder("/USB/b.mp3", 0))
        assertNull(shares.createList(listOf("/USB/Films"), "", 0))
        assertEquals("1 video", shares.createList(listOf("/USB/Films/a.mp4"), "  ", 0)!!.title)
        val again = Shares(fs, store)
        val byToken = again.list().associateBy { it.token }
        assertEquals(folder, byToken[folder.token])
        assertEquals(list, byToken[list.token])
        assertEquals(Shares.Kind.LIST, byToken.getValue(list.token).kind)
        assertEquals("Mix | 1", byToken.getValue(list.token).title)
        assertEquals(2, again.itemsOf(list).size)
        assertEquals("Films", again.titleOf(folder))
        assertEquals("/USB/Films", again.pathOf(folder))
        assertNull(again.pathOf(list))
        assertNull(again.fileOf(folder))
        assertEquals("/s/${folder.token}/", Shares.urlOf(folder))
        assertTrue(again.delete(list.token))
    }

    @Test fun visitorsCommentAndOnlyTheOwnerDescribes() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.mp4").writeText("0123456789")
        val token = field(s.link("/Drive%20A/a.mp4"), "token")
        // The owner's description goes through the logged-in API, with the page's header.
        val described = s.req("POST", "/api/notes?token=$token", "Our trip <to> the beach\nDay 1".toByteArray(), headers = page)
        assertEquals(described.text, 200, described.status)
        assertEquals(403, s.req("POST", "/api/notes?token=$token", "x".toByteArray()).status)
        // The internet reaches no notes API at all.
        assertEquals(404, s.req("POST", "/api/notes?token=$token", "x".toByteArray(), headers = page, login = false, port = s.publicPort).status)
        // Visitors comment over the internet: the Funnel helper tells who they are.
        val pub = mapOf("Accept" to "application/json", "X-Forwarded-For" to "203.0.113.42")
        val c1 = s.req("POST", "/s/$token/a.mp4?comment", "name=&text=Nice+%3Cb%3Evideo%3C%2Fb%3E".toByteArray(), headers = pub, login = false, port = s.publicPort)
        assertEquals(c1.text, 201, c1.status)
        assertEquals("203.0.113.x", field(c1.text, "name"))
        assertFalse(c1.text.contains("203.0.113.42"))
        val c2 = s.req("POST", "/s/$token/a.mp4?comment", "name=Ana&text=Hi".toByteArray(), headers = pub, login = false, port = s.publicPort)
        assertEquals("Ana", field(c2.text, "name"))
        // Without the page's script, a form post goes back to the page.
        val form = s.req("POST", "/s/$token/a.mp4?comment", "text=From+a+form".toByteArray(), headers = mapOf("X-Forwarded-For" to "198.51.100.7"), login = false, port = s.publicPort)
        assertEquals(303, form.status)
        assertEquals("/s/$token/a.mp4#comments", form.header("location"))
        // The page shows the description and the comments, newest first, escaped, and never a full IP.
        val pg = s.req("GET", "/s/$token/a.mp4", headers = browser, login = false, port = s.publicPort).text
        assertTrue(pg.contains("<div class=\"desc\">Our trip &lt;to&gt; the beach\nDay 1</div>"))
        assertTrue(pg.contains("Nice &lt;b&gt;video&lt;/b&gt;"))
        assertTrue(pg.indexOf("From a form") < pg.indexOf("<b>Ana</b>"))
        assertTrue(pg.contains("<b>203.0.113.x</b>"))
        assertFalse(pg.contains("203.0.113.42") || pg.contains("198.51.100.7"))
        assertEquals("(3)", Regex("id=\"cn\">([^<]*)<").find(pg)!!.groupValues[1])
        // The owner sees the full IPs, deletes a comment and turns comments off.
        val owner = s.req("GET", "/api/notes?token=$token").text
        assertTrue(owner.contains("\"ip\":\"203.0.113.42\"") && owner.contains("\"ip\":\"198.51.100.7\""))
        assertEquals("3", field(s.req("GET", "/api/shares").text, "comments"))
        val oldest = Regex("\"id\":\"([0-9a-f]+)\"").findAll(owner).last().groupValues[1]
        assertEquals(200, s.req("DELETE", "/api/notes?token=$token&id=$oldest", headers = page).status)
        assertFalse(s.req("GET", "/s/$token/a.mp4", headers = browser, login = false).text.contains("Nice &lt;b&gt;"))
        assertEquals(200, s.req("POST", "/api/notes?token=$token&comments=off", headers = page).status)
        val off = s.req("GET", "/s/$token/a.mp4", headers = browser, login = false).text
        assertFalse(off.contains("id=\"comments\""))
        assertTrue(off.contains("class=\"desc\""))
        assertEquals(403, s.req("POST", "/s/$token/a.mp4?comment", "text=x".toByteArray(), headers = pub, login = false, port = s.publicPort).status)
        // Deleting the link deletes what was written about it.
        s.req("DELETE", "/api/shares?token=$token", headers = page)
        assertEquals(404, s.req("GET", "/api/notes?token=$token").status)
    }

    @Test fun linkExpiresAndADeletedFileGives404() = TestServer(tmp.root).use { s ->
        File(s.driveA, "a.bin").writeText("x")
        File(s.driveA, "b.bin").writeText("y")
        val a = s.link("/Drive%20A/a.bin", days = 2)
        val b = field(s.link("/Drive%20A/b.bin"), "token")
        assertEquals((s.clock + 2 * 86_400_000L).toString(), field(a, "expires"))
        s.clock += 2 * 86_400_000L - 1
        assertEquals(200, s.req("GET", "/s/${field(a, "token")}", login = false).status)
        s.clock += 1
        assertEquals(404, s.req("GET", "/s/${field(a, "token")}", login = false).status)
        assertFalse(s.req("GET", "/api/shares").text.contains(field(a, "token")))
        assertEquals(1, s.shareStore.saved.size)

        File(s.driveA, "b.bin").delete()
        assertEquals(404, s.req("GET", "/s/$b", login = false).status)
        assertEquals("true", field(s.req("GET", "/api/shares").text, "missing"))
    }

    @Test fun linksSurviveARestartAndFollowADriveRename() {
        val root = tmp.newFolder("drive")
        File(root, "a.bin").writeText("x")
        var driveName = "USB"
        val saved = HashMap<String, String>()
        val store = object : Shares.Store {
            override fun load() = saved.toMap()
            override fun save(shares: Map<String, String>) { saved.clear(); saved.putAll(shares) }
        }
        val fs = VirtualFs({ listOf(Drive(driveName, root)) }, cacheMs = 0)
        val share = Shares(fs, store).create("/USB/a.bin", 0)!!
        assertNull(Shares(fs, store).create("/USB/none.bin", 0))

        val restarted = Shares(fs, store)
        assertEquals(listOf(share), restarted.list())
        driveName = "Stick"
        fs.invalidate() // as renaming a drive does
        assertEquals("/Stick/a.bin", restarted.pathOf(share))
        assertEquals(File(root, "a.bin").absoluteFile, restarted.fileOf(share)!!.absoluteFile)
        assertTrue(restarted.delete(share.token))
        assertTrue(Shares(fs, store).list().isEmpty())
    }

    @Test fun linkForARealPathOnlyInsideADrive() {
        val root = tmp.newFolder("drive")
        val inside = File(root, "sub/a.bin").apply { parentFile!!.mkdirs(); writeText("x") }
        val outside = tmp.newFile("outside.bin")
        val store = TestServer.MemoryShares()
        val shares = Shares(VirtualFs({ listOf(Drive("USB", root)) }, cacheMs = 0), store)
        val share = shares.createForFile(inside, 0)!!
        assertEquals("/s/${share.token}/a.bin", Shares.urlOf(share))
        assertEquals("/USB/sub/a.bin", shares.pathOf(share))
        assertNull(shares.createForFile(outside, 0))
        assertNull(shares.createForFile(File(root, "sub/../../outside.bin"), 0))
        assertNull(shares.createForFile(File(root, "sub"), 0))
        assertNull(shares.createForFile(inside, -1))
        assertEquals(1, store.saved.size)
    }

    @Test fun fileOutsideEveryDriveIsNeverServed() {
        val root = tmp.newFolder("drive")
        val outside = tmp.newFile("outside.txt").apply { writeText("private") }
        val store = object : Shares.Store {
            // A tampered store pointing at a file that is not on a shared drive.
            override fun load() = mapOf("f".repeat(32) to "1|0|0|${outside.absolutePath}")
            override fun save(shares: Map<String, String>) {}
        }
        val shares = Shares(VirtualFs({ listOf(Drive("USB", root)) }, cacheMs = 0), store)
        assertNull(shares.fileOf(shares.list().single()))
        assertNull(shares.pathOf(shares.list().single()))
    }
}
