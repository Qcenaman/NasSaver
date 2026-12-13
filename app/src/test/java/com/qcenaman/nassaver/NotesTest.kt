package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.share.Notes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NotesTest {
    @Test fun notesSurviveTabsNewlinesAndBackslashes() {
        val n = Notes.Note("Line 1\n\tTabbed \\ back", false, listOf(Notes.Comment("ab12", 5, "203.0.113.9", "Ana\\B", "hi\nthere\t!")))
        assertEquals(n, Notes.Note.decode(n.encode()))
        assertEquals(Notes.Note(), Notes.Note.decode(""))
    }

    @Test fun ipsArePartlyHidden() {
        assertEquals("203.0.113.x", Notes.maskIp("203.0.113.42"))
        assertEquals("2001:db8:85a3:x", Notes.maskIp("2001:db8:85a3:8d3:1319:8a2e:370:7348"))
        assertEquals("2001:db8::x", Notes.maskIp("2001:db8::1"))
        assertEquals("Ana", Notes.Comment("1", 0, "203.0.113.42", "Ana", "x").shown)
        assertEquals("203.0.113.x", Notes.Comment("1", 0, "203.0.113.42", "", "x").shown)
    }

    @Test fun commentsAreLimited() {
        var t = 0L
        val notes = Notes(TestServer.MemoryShares(), now = { t })
        repeat(Notes.PER_MINUTE) { assertTrue(notes.comment("tok", "1.2.3.4", "", "c$it") is Notes.Result.Added) }
        assertTrue(notes.comment("tok", "1.2.3.4", "", "six") is Notes.Result.TooFast)
        assertTrue(notes.comment("tok", "5.6.7.8", "", "another visitor") is Notes.Result.Added)
        t += 61_000
        assertTrue(notes.comment("tok", "1.2.3.4", "", "a minute later") is Notes.Result.Added)
        assertTrue(notes.comment("tok", "9.9.9.9", "", " \n ") is Notes.Result.Empty)
        val long = notes.comment("tok", "8.8.8.8", "n".repeat(99) + "\n", "t".repeat(5000)) as Notes.Result.Added
        assertEquals(Notes.MAX_NAME, long.comment.name.length)
        assertEquals(Notes.MAX_TEXT, long.comment.text.length)
        notes.setCommentsOn("tok", false)
        assertTrue(notes.comment("tok", "7.7.7.7", "", "x") is Notes.Result.Off)
        notes.drop(listOf("tok"))
        assertEquals(Notes.Note(), notes.of("tok"))
    }

    @Test fun aMovedFolderTakesItsFilesNotesAndADeletedOneDropsThem() {
        val store = TestServer.MemoryShares()
        val notes = Notes(store)
        val dir = File("/storage/X/Films")
        notes.describe(Notes.fileKey(File(dir, "a.mp4")), "A")
        notes.describe(Notes.fileKey(File(dir, "sub/b.mp3")), "B")
        notes.describe(Notes.fileKey(File("/storage/X/Films2/c.mp4")), "C")
        notes.moved(dir, File("/storage/Y/Old films"))
        assertEquals("A", notes.of(Notes.fileKey(File("/storage/Y/Old films/a.mp4"))).description)
        assertEquals("B", notes.of(Notes.fileKey(File("/storage/Y/Old films/sub/b.mp3"))).description)
        // A folder whose name only starts the same stays where it is.
        assertEquals("C", notes.of(Notes.fileKey(File("/storage/X/Films2/c.mp4"))).description)
        assertEquals(Notes.Note(), notes.of(Notes.fileKey(File(dir, "a.mp4"))))
        notes.moved(File("/storage/Y/Old films"), null)
        assertEquals(setOf(Notes.fileKey(File("/storage/X/Films2/c.mp4"))), store.saved.keys)
    }
}
