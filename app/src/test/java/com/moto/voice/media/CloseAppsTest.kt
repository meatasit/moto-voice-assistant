package com.moto.voice.media

import com.moto.voice.bt.MediaNotificationRules
import com.moto.voice.nlu.ErrorSpeech
import com.moto.voice.nlu.Persona
import com.moto.voice.nlu.PersonaHolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.14 — what "ปิดแอป" reports, and what it is allowed to say.
 *
 * Field log 1797900533372: both of the rider's close attempts were answered "ปิด…ให้แล้วค่ะ"
 * while the app had only been paused. The rule pinned here: "ปิดแล้ว" is spoken only when the
 * session is observed gone afterwards; a session that is still listed gets the line that says
 * it could not be closed.
 */
class CloseAppsTest {

    private val yt = MediaSessions.YOUTUBE_PKG
    private val sp = MediaOrchestrator.SPOTIFY_PKG

    private fun report(vararg o: Pair<String, CloseApps.Outcome>, permission: Boolean = true) =
        CloseApps.Report(linkedMapOf(*o), permission)

    @Test fun outcomeFromBeforeAndAfter() {
        assertEquals(CloseApps.Outcome.Gone, CloseApps.outcome(hadSession = true, hasSessionAfter = false))
        assertEquals(CloseApps.Outcome.StillThere, CloseApps.outcome(hadSession = true, hasSessionAfter = true))
        assertEquals(CloseApps.Outcome.NotRunning, CloseApps.outcome(hadSession = false, hasSessionAfter = false))
        // A session that showed up during the close (Spotify auto-resume) is not closed either.
        assertEquals(CloseApps.Outcome.StillThere, CloseApps.outcome(hadSession = false, hasSessionAfter = true))
    }

    @Test fun doneOnlyWhenEverySessionIsGoneOrWasNeverThere() {
        assertEquals(CloseApps.Line.Done, CloseApps.lineFor(report(yt to CloseApps.Outcome.Gone, sp to CloseApps.Outcome.Gone)))
        assertEquals(CloseApps.Line.Done, CloseApps.lineFor(report(yt to CloseApps.Outcome.Gone, sp to CloseApps.Outcome.NotRunning)))
    }

    @Test fun anySessionLeftIsPartial() {
        val r = report(yt to CloseApps.Outcome.StillThere, sp to CloseApps.Outcome.Gone)
        assertEquals(CloseApps.Line.Partial, CloseApps.lineFor(r))
        assertEquals(listOf(yt), CloseApps.stillThere(r))
    }

    @Test fun nothingOpen() =
        assertEquals(
            CloseApps.Line.NothingOpen,
            CloseApps.lineFor(report(yt to CloseApps.Outcome.NotRunning, sp to CloseApps.Outcome.NotRunning)),
        )

    @Test fun noPermissionWinsOverEverything() =
        assertEquals(CloseApps.Line.NoPermission, CloseApps.lineFor(CloseApps.Report(emptyMap(), hasPermission = false)))

    @Test fun packagesAreYoutubeFirstAndOnlyWhatWasNamed() {
        assertEquals(listOf(yt, sp), CloseApps.packagesFor(setOf(CloseApps.SPOTIFY, CloseApps.YOUTUBE)))
        assertEquals(listOf(sp), CloseApps.packagesFor(setOf(CloseApps.SPOTIFY)))
    }

    @Test fun spokenNames() {
        assertEquals("ยูทูบกับสปอติฟาย", CloseApps.spokenNames(listOf(yt, sp)))
        assertEquals("สปอติฟาย", CloseApps.spokenNames(listOf(sp)))
    }

    @Test fun opNamesCarryTheStateLeftBehind() {
        assertEquals("closeApp→sessionGone", CloseApps.opName(CloseApps.Outcome.Gone, null))
        assertEquals("closeApp→sessionStill(stopped)", CloseApps.opName(CloseApps.Outcome.StillThere, "stopped"))
        assertEquals("closeApp→notRunning", CloseApps.opName(CloseApps.Outcome.NotRunning, null))
    }

    @Test fun doneAndPartialLinesNeverSayTheSameThing() {
        PersonaHolder.set(Persona.Feminine)
        val done = ErrorSpeech.closeAppsDone("ยูทูบ")
        val partial = ErrorSpeech.closeAppsPartial("ยูทูบ")
        assertTrue(done.startsWith("ปิดยูทูบแล้ว"))
        assertTrue(partial.contains("ปิดแอปให้ไม่ได้"))
        assertFalse("the partial line must not claim a close", partial.startsWith("ปิด"))
    }

    @Test fun mediaNotificationRule() {
        assertTrue(MediaNotificationRules.isMedia(hasMediaSession = true, category = null))
        assertTrue(MediaNotificationRules.isMedia(hasMediaSession = false, category = "transport"))
        assertFalse(MediaNotificationRules.isMedia(hasMediaSession = false, category = "recommendation"))
    }

    @Test fun notificationDescriptionForTheTvHint() {
        assertEquals("0", MediaNotificationRules.describe(emptyList()))
        assertEquals(
            "media playback:Tomorrowland|cast:Connected to Living Room TV",
            MediaNotificationRules.describe(
                listOf(
                    MediaNotificationRules.Item("playback", "Tomorrowland", media = true),
                    MediaNotificationRules.Item("cast", "Connected   to Living Room TV", media = false),
                )
            ),
        )
        val long = MediaNotificationRules.describe(List(20) { MediaNotificationRules.Item("c$it", "x".repeat(60), false) })
        assertTrue(long.length <= 241)
        assertTrue(long.endsWith("…"))
    }
}
