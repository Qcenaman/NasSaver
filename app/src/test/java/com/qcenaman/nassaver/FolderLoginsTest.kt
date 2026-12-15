package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.auth.Auth
import com.qcenaman.nassaver.core.http.MiniJson
import com.qcenaman.nassaver.core.share.FolderLogins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderLoginsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val id = "0123456789abcdef0123456789abcdef"
    private val form = mapOf("Content-Type" to "application/x-www-form-urlencoded")

    /** The same numbers Python's hmac and hashlib.pbkdf2_hmac give, so the tablet and the TV agree. */
    @Test fun signingAndHashingMatchPython() {
        assertEquals(
            "b6289cb5cee40632cd9ff0bc2ab71c55c7ab84170773435790a230bcda7ef7ea",
            FolderLogins.hmacHex("k3y-text", "GET\n/nas/f/$id/a%20b.mp4?epoch=2\n1765400000000"),
        )
        val salt = ByteArray(16) { (it * 0x11).toByte() }
        assertEquals("cce773086af33f8f7f922c067fe4dbc882e5df4de9739e27de3cba7ed67efe77", FakeTablet.hex(Auth.hash("pässwörd!", salt, 10_000)))
    }

    @Test fun jsonReader() {
        val v = MiniJson.parse(SAMPLE) as Map<*, *>
        assertEquals(listOf(1L, -2.5, true, null, "x\"é\n"), v["a"])
        assertEquals(emptyMap<String, Any>(), v["b"])
        for (bad in BAD) assertTrue(bad, runCatching { MiniJson.parse(bad) }.exceptionOrNull() is MiniJson.BadJson)
    }

    @Test fun personLogsInAndUsesTheirFolderOnTheTablet() = TestServer(tmp.root).use { s ->
        FakeTablet(s.logins.status().key).use { t ->
            val ana = t.add(id, "Ana", "secret-pass1", "Ana Silva", 100)
            ana.files["a.mp4"] = "0123456789".toByteArray()
            ana.files["b.txt"] = "hi".toByteArray()
            assertNull(s.logins.setUrl("ftp://x"))
            val st = s.logins.setUrl(t.url + "/")!!
            assertEquals(st.error, 1, st.users)
            val pub = s.publicPort
            fun get(path: String, cookie: String? = null, h: Map<String, String> = emptyMap()) =
                s.req("GET", path, headers = h + (cookie?.let { mapOf("Cookie" to it) } ?: emptyMap()), login = false, port = pub)

            assertEquals("/u/$id/", get("/u/$id").header("location"))
            assertEquals(404, get("/u/ffffffffffffffffffffffffffffffff/").status)
            val page = get("/u/$id/")
            assertTrue(page.text.contains("Log in") && !page.text.contains("a.mp4"))
            assertEquals(401, get("/u/$id/a.mp4").status)

            val wrong = s.req("POST", "/u/$id/?login", "name=Ana&password=nope-nope".toByteArray(), form, login = false, port = pub)
            assertEquals(401, wrong.status)
            assertTrue(wrong.text.contains("Wrong name or password."))
            val ok = s.req("POST", "/u/$id/?login", "name=aNA&password=secret-pass1".toByteArray(), form + ("X-Forwarded-For" to "203.0.113.5"), login = false, port = pub)
            assertEquals(ok.text, 303, ok.status)
            val set = ok.header("set-cookie")!!
            assertTrue(set, set.startsWith("nsu=") && set.contains("Path=/u/$id/") && set.contains("HttpOnly") && set.contains("SameSite=Lax") && set.contains("Secure"))
            val cookie = set.substringBefore(';')

            val folder = get("/u/$id/", cookie)
            assertEquals(200, folder.status)
            assertTrue(folder.text.contains("Ana Silva's folder") && folder.text.contains("a.mp4") && folder.text.contains("b.txt") && folder.text.contains("Log out"))
            val part = get("/u/$id/a.mp4?view", cookie, mapOf("Range" to "bytes=2-5"))
            assertEquals(206, part.status)
            assertEquals("2345", part.text)
            assertEquals("video/mp4", part.header("content-type"))
            assertEquals("bytes 2-5/10", part.header("content-range"))
            assertTrue(part.header("content-disposition")!!.startsWith("inline"))
            val whole = get("/u/$id/b.txt", cookie)
            assertEquals("hi", whole.text)
            assertTrue(whole.header("content-disposition")!!.startsWith("attachment"))

            val up = s.req("PUT", "/u/$id/new%20one.txt", "hello".toByteArray(), mapOf("Cookie" to cookie), login = false, port = pub)
            assertEquals(up.text, 201, up.status)
            assertEquals("hello", ana.files["new one.txt"]!!.decodeToString())
            val big = s.req("PUT", "/u/$id/big.bin", ByteArray(200), mapOf("Cookie" to cookie), login = false, port = pub)
            assertEquals(507, big.status)
            assertTrue(big.text.contains("full"))
            assertEquals(204, s.req("DELETE", "/u/$id/b.txt", headers = mapOf("Cookie" to cookie), login = false, port = pub).status)
            assertFalse(ana.files.containsKey("b.txt"))
            assertEquals(404, s.req("DELETE", "/u/$id/b.txt", headers = mapOf("Cookie" to cookie), login = false, port = pub).status)
            assertEquals(401, s.req("DELETE", "/u/$id/a.mp4", headers = mapOf("Cookie" to "nsu=1.99999999999999.abc"), login = false, port = pub).status)
            assertTrue(get("/u/$id/", "nsu=1.99999999999999.abc").text.contains("Log in"))
            assertEquals(0, t.badSignatures)

            // "@claude resetlogin" in WhatsApp: the old session ends at once and the new login works.
            ana.reset("Bia", "new-pass-22")
            val after = get("/u/$id/", cookie)
            assertTrue(after.text.contains("Your login was changed"))
            assertTrue(after.header("set-cookie")!!.contains("Max-Age=0"))
            s.clock += 11_000
            assertEquals(401, s.req("POST", "/u/$id/?login", "name=Ana&password=secret-pass1".toByteArray(), form, login = false, port = pub).status)
            val again = s.req("POST", "/u/$id/?login", "name=bia&password=new-pass-22".toByteArray(), form, login = false, port = pub)
            assertEquals(303, again.status)
            val cookie2 = again.header("set-cookie")!!.substringBefore(';')
            assertTrue(get("/u/$id/", cookie2).text.contains("a.mp4"))

            val out = s.req("POST", "/u/$id/?logout", headers = mapOf("Cookie" to cookie2), login = false, port = pub)
            assertTrue(out.header("set-cookie")!!.contains("Max-Age=0"))
            // Over the home network the cookie isn't marked Secure (no HTTPS there).
            val lan = s.req("POST", "/u/$id/?login", "name=Bia&password=new-pass-22".toByteArray(), form, login = false)
            assertFalse(lan.header("set-cookie")!!.contains("Secure"))

            // With the tablet unreachable, the password is still checked here, and the folder says it can't be reached.
            assertTrue(s.logins.setUrl("http://127.0.0.1:1")!!.error.isNotEmpty())
            s.clock += 61_000
            val offline = s.req("POST", "/u/$id/?login", "name=Bia&password=new-pass-22".toByteArray(), form, login = false, port = pub)
            assertEquals(303, offline.status)
            val down = get("/u/$id/", offline.header("set-cookie")!!.substringBefore(';'))
            assertEquals(503, down.status)
            assertTrue(down.text.contains("can't be reached"))
            assertFalse(s.logLines.any { it.contains("secret-pass1") || it.contains("new-pass-22") })
        }
    }

    @Test fun wrongPasswordsLockThatAddressOut() = TestServer(tmp.root).use { s ->
        FakeTablet(s.logins.status().key).use { t ->
            t.add(id, "Ana", "secret-pass1", "Ana Silva", 100)
            s.logins.setUrl(t.url)
            val h = form + ("X-Forwarded-For" to "192.0.2.77")
            repeat(5) {
                assertEquals(401, s.req("POST", "/u/$id/?login", "name=Ana&password=wrong-$it".toByteArray(), h, login = false, port = s.publicPort).status)
            }
            val locked = s.req("POST", "/u/$id/?login", "name=Ana&password=secret-pass1".toByteArray(), h, login = false, port = s.publicPort)
            assertEquals(429, locked.status)
            assertTrue(locked.text.contains("Too many tries"))
            // Someone else, from another address, is not locked out.
            val other = form + ("X-Forwarded-For" to "198.51.100.1")
            assertEquals(303, s.req("POST", "/u/$id/?login", "name=Ana&password=secret-pass1".toByteArray(), other, login = false, port = s.publicPort).status)
            s.clock += 15 * 60_000L + 1
            assertEquals(303, s.req("POST", "/u/$id/?login", "name=Ana&password=secret-pass1".toByteArray(), h, login = false, port = s.publicPort).status)
        }
    }

    /** QwenRoom's folders on the laptop: a second source with its own key, subfolders, and "@local" to reset the login. */
    @Test fun laptopFoldersWithSubfolders() = TestServer(tmp.root).use { s ->
        val laptopKey = s.logins.status(FolderLogins.Source.LAPTOP).key
        assertFalse(laptopKey == s.logins.status().key)
        FakeTablet(s.logins.status().key).use { tablet ->
            FakeTablet(laptopKey).use { laptop ->
                tablet.add(id, "Ana", "secret-pass1", "Ana Silva", 100)
                val lid = "fedcba9876543210fedcba9876543210"
                val rui = laptop.add(lid, "Rui", "rui-pass-11", "Rui", 1000)
                rui.files["top.txt"] = "t".toByteArray()
                rui.files["Projects/plan.txt"] = "plan".toByteArray()
                rui.files["Projects/old/notes.txt"] = "n".toByteArray()
                assertEquals(1, s.logins.setUrl(tablet.url)!!.users)
                val st = s.logins.setUrl(laptop.url, FolderLogins.Source.LAPTOP)!!
                assertEquals(st.error, 1, st.users)
                assertEquals(1, s.logins.status().users)
                val pub = s.publicPort
                fun get(path: String, cookie: String? = null) =
                    s.req("GET", path, headers = cookie?.let { mapOf("Cookie" to it) } ?: emptyMap(), login = false, port = pub)

                val page = get("/u/$lid/")
                assertTrue(page.text.contains("@local resetlogin") && !page.text.contains("@claude"))
                assertTrue(get("/u/$id/").text.contains("@claude resetlogin"))
                assertEquals("/u/$lid/", get("/u/$lid/Projects/").header("location"))
                // A tablet password doesn't open a laptop folder.
                assertEquals(401, s.req("POST", "/u/$lid/?login", "name=Ana&password=secret-pass1".toByteArray(), form, login = false, port = pub).status)
                val ok = s.req("POST", "/u/$lid/?login", "name=rui&password=rui-pass-11".toByteArray(), form, login = false, port = pub)
                assertEquals(ok.text, 303, ok.status)
                val cookie = ok.header("set-cookie")!!.substringBefore(';')

                val home = get("/u/$lid/", cookie)
                assertTrue(home.text, home.text.contains("top.txt") && home.text.contains("href=\"Projects/\"") && !home.text.contains("plan.txt"))
                val sub = get("/u/$lid/Projects/", cookie)
                assertEquals(200, sub.status)
                assertTrue(sub.text, sub.text.contains("plan.txt") && sub.text.contains("href=\"old/\"") && sub.text.contains("href=\"../\""))
                assertTrue(sub.text.contains("action=\"../?logout\""))
                assertEquals("plan", get("/u/$lid/Projects/plan.txt", cookie).text)
                assertEquals("n", get("/u/$lid/Projects/old/notes.txt", cookie).text)
                val up = s.req("PUT", "/u/$lid/Projects/new.txt", "x".toByteArray(), mapOf("Cookie" to cookie), login = false, port = pub)
                assertEquals(up.text, 201, up.status)
                assertEquals("x", rui.files["Projects/new.txt"]!!.decodeToString())
                assertEquals(204, s.req("DELETE", "/u/$lid/Projects/new.txt", headers = mapOf("Cookie" to cookie), login = false, port = pub).status)
                assertEquals(400, get("/u/$lid/.hidden/", cookie).status)
                // The tablet's cookie doesn't reach the laptop folder, and the other way round.
                assertTrue(get("/u/$id/", cookie).text.contains("Log in"))
                assertEquals(0, laptop.badSignatures)
                assertEquals(0, tablet.badSignatures)
            }
        }
    }

    @Test fun aWrongKeyGetsNothing() = TestServer(tmp.root).use { s ->
        FakeTablet("not-the-key").use { t ->
            t.add(id, "Ana", "secret-pass1", "Ana Silva", 100)
            val st = s.logins.setUrl(t.url)!!
            assertEquals(0, st.users)
            assertTrue(st.error, st.error.contains("401"))
            assertEquals(404, s.req("GET", "/u/$id/", login = false, port = s.publicPort).status)
        }
    }

    private companion object {
        const val SAMPLE = "\u007b\"a\":[1,-2.5,true,null,\"x\\\"\\u00e9\\n\"],\"b\":\u007b\u007d\u007d"
        val BAD = listOf("", "\u007b", "[1,]", "\u007b\"a\" 1\u007d", "tru", "\"x", "1 2", "[".repeat(50) + "]".repeat(50))
    }
}
