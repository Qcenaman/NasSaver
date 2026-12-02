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
