package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Official115ReturnAnnouncementsTest {
    private class RecordingEngine {
        val sent = mutableListOf<String>()

        fun j(text: String) {
            sent += text
        }
    }

    @Test
    fun `official announcement text matches the english engine text`() {
        assertEquals(
            "Game ended by host. Returning to battleroom in 5 seconds...",
            Official115ReturnAnnouncementPolicy.officialText(5),
        )
    }

    @Test
    fun `default mode passes the official announcement through`() {
        val engine = RecordingEngine()
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(engine, managed = false, expected = text).use {
            Official115ReturnAnnouncements.dispatch(engine, text)
        }
        assertEquals(listOf(text), engine.sent)
    }

    @Test
    fun `managed exact official call is suppressed without touching the engine`() {
        val engine = RecordingEngine()
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(engine, managed = true, expected = text).use {
            Official115ReturnAnnouncements.dispatch(engine, text)
        }
        assertEquals(emptyList<String>(), engine.sent)
    }

    @Test
    fun `player or direct message with the same text is not suppressed`() {
        val engine = RecordingEngine()
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(engine, managed = true, expected = text).use {
            // 玩家聊天/普通消息不经过 d(float) 的接点，直接调用官方 j(String)。
            engine.j(text)
        }
        assertEquals(listOf(text), engine.sent)
        assertFalse(
            Official115ReturnAnnouncementPolicy.shouldSuppress(
                managed = true,
                inOfficialCall = false,
                sameEngine = true,
                expected = text,
                text = text,
            ),
        )
    }

    @Test
    fun `other announcements and other engines are not suppressed`() {
        val engine = RecordingEngine()
        val other = RecordingEngine()
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(engine, managed = true, expected = text).use {
            Official115ReturnAnnouncements.dispatch(engine, Official115ReturnAnnouncementPolicy.officialText(7))
            Official115ReturnAnnouncements.dispatch(other, text)
        }
        assertEquals(
            listOf(text),
            other.sent,
        )
        assertEquals(listOf(Official115ReturnAnnouncementPolicy.officialText(7)), engine.sent)
    }

    @Test
    fun `scope closes after suppression`() {
        val engine = RecordingEngine()
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(engine, managed = true, expected = text).close()
        Official115ReturnAnnouncements.dispatch(engine, text)
        assertEquals(listOf(text), engine.sent)
    }

    @Test
    fun `policy requires every condition`() {
        val text = Official115ReturnAnnouncementPolicy.officialText(5)
        assertTrue(Official115ReturnAnnouncementPolicy.shouldSuppress(true, true, true, text, text))
        assertFalse(Official115ReturnAnnouncementPolicy.shouldSuppress(false, true, true, text, text))
        assertFalse(Official115ReturnAnnouncementPolicy.shouldSuppress(true, false, true, text, text))
        assertFalse(Official115ReturnAnnouncementPolicy.shouldSuppress(true, true, false, text, text))
        assertFalse(Official115ReturnAnnouncementPolicy.shouldSuppress(true, true, true, text, "$text "))
        assertFalse(Official115ReturnAnnouncementPolicy.shouldSuppress(true, true, true, null, text))
    }
}
