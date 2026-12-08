package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.share.Spaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpaceTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun TestServer.folder(quotaMb: Long = 100): Spaces.Space =
        spaces.create("Ana", File(driveA, "people/ana"), quotaMb * Spaces.MB)!!

    @Test fun folderWorksWithoutLoginOnBothListeners() = TestServer(tmp.root).use { s ->
        val f = s.folder()
        val url = Spaces.urlOf(f)
        assertEquals("/f/${f.token}/", url)
        for (port in listOf(s.port, s.publicPort)) {
            val name = "pic $port.png"
            val put = s.req("PUT", url + "pic%20$port.png", body = "png!".toByteArray(), login = false, port = port)
            assertEquals(put.text, 201, put.status)
            assertEquals("png!", File(s.driveA, "people/ana/$name").readText())
            val get = s.req("GET", url + "pic%20$port.png", login = false, port = port)
            assertEquals("png!", get.text)
            assertEquals("application/octet-stream", get.header("content-type"))
            assertEquals("image/png", s.req("GET", url + "pic%20$port.png?view", login = false, port = port).header("content-type"))
            val page = s.req("GET", url, login = false, port = port)
            assertEquals(200, page.status)
            assertTrue(page.text.contains("Ana's folder"))
            assertTrue(page.text.contains(name))
            assertEquals(204, s.req("DELETE", url + "pic%20$port.png", login = false, port = port).status)
            assertFalse(File(s.driveA, "people/ana/$name").exists())
        }
        assertEquals(302, s.req("GET", "/f/${f.token}", login = false, port = s.publicPort).status)
    }

    @Test fun nothingOutsideTheFolderIsReachable() = TestServer(tmp.root).use { s ->
        File(s.driveA, "secret.txt").writeText("no")
        val f = s.folder()
        val url = Spaces.urlOf(f)
        for (bad in listOf("..%2Fsecret.txt", "..%5Csecret.txt", "%2E%2E/secret.txt", ".hidden", "sub/x.txt")) {
            val r = s.req("GET", url + bad, login = false, port = s.publicPort)
            assertTrue("$bad -> ${r.status}", r.status == 400 || r.status == 404)
            assertFalse(r.text.contains("no\n") && r.text == "no")
        }
        assertEquals(400, s.req("PUT", url + "..%2Fevil.txt", body = "x".toByteArray(), login = false, port = s.publicPort).status)
        assertFalse(File(s.driveA, "people/evil.txt").exists())
        assertEquals(404, s.req("GET", "/f/0123456789abcdef0123456789abcdef/", login = false, port = s.publicPort).status)
        // The rest of NasSaver stays closed on the public listener.
        assertEquals(404, s.req("GET", "/dav/Drive%20A/secret.txt", login = false, port = s.publicPort).status)
    }

    @Test fun theSizeLimitHolds() = TestServer(tmp.root).use { s ->
        val f = s.folder(100)
        val url = Spaces.urlOf(f)
        File(s.driveA, "people/ana/big.bin").outputStream().use { o -> o.channel.position(100 * Spaces.MB - 30); o.write(ByteArray(10)) }
        val r = s.req("PUT", url + "more.bin", body = ByteArray(30), login = false, port = s.publicPort)
        assertEquals(507, r.status)
        assertTrue(r.text.contains("full"))
        assertFalse(File(s.driveA, "people/ana/more.bin").exists())
        assertEquals(201, s.req("PUT", url + "ok.bin", body = ByteArray(20), login = false, port = s.publicPort).status)
        // Replacing a file only counts the difference.
        assertEquals(204, s.req("PUT", url + "ok.bin", body = ByteArray(20), login = false, port = s.publicPort).status)
    }

    @Test fun limitsAndLinksAreKept() = TestServer(tmp.root).use { s ->
        val a = s.spaces.create("Ana", File(s.driveA, "x"), 1)!!
        assertEquals(Spaces.MIN_QUOTA, a.quota)
        val b = s.spaces.create("Ana B", File(s.driveA, "x"), 50_000 * Spaces.MB)!!
        assertEquals(a.token, b.token)
        assertEquals(Spaces.MAX_QUOTA, b.quota)
        assertEquals(5L * 1024 * 1024 * 1024, Spaces.DEFAULT_QUOTA)
        assertNull(s.spaces.create("drive", s.driveA))
        assertNull(s.spaces.create("outside", File(tmp.root, "elsewhere")))
        assertTrue(s.spaces.delete(a.token))
        assertNull(s.spaces.find(a.token))
        assertTrue(File(s.driveA, "x").isDirectory)
        assertNotNull(Spaces.Space.decode("t", Spaces.Space("t", "A|B".replace('|', ' '), "/d/x", 5, 1).encode()))
    }
}
