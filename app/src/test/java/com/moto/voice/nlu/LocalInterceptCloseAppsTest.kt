package com.moto.voice.nlu

import com.moto.voice.media.CloseApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.14 — "ปิด YouTube" / "ปิด Spotify" / "ปิดแอป" is caught locally.
 *
 * Field log 1797900533372: the rider said "ปิด app youtube" (entry 1796990070128) and
 * "ปิด spotify" (entry 1797507978177). Both went to the webhook, came back `action=stop`, only
 * paused the apps, and Javis answered "ปิด…ให้แล้วค่ะ". The rider wants a real close so the next
 * locked open starts cold.
 *
 * The guards matter as much as the matches: Thai writes "เปิด" (open) as เ + ปิด with no space,
 * so a careless "ปิด" search would turn every "เปิด youtube …" into a close.
 */
class LocalInterceptCloseAppsTest {

    private val both = setOf(CloseApps.YOUTUBE, CloseApps.SPOTIFY)

    private fun targets(text: String): Set<String> {
        val i = LocalIntercept.match(text)
        assertTrue("'$text' → $i, expected CloseApps", i is LocalIntercept.Intercept.CloseApps)
        return (i as LocalIntercept.Intercept.CloseApps).targets
    }

    // ─── The two field-log sentences ──────────────────────────────────────────

    @Test fun fieldLogCloseAppYoutube() = assertEquals(setOf(CloseApps.YOUTUBE), targets("ปิด app youtube"))

    @Test fun fieldLogCloseSpotify() = assertEquals(setOf(CloseApps.SPOTIFY), targets("ปิด spotify"))

    // ─── The rider's own wording for the feature ──────────────────────────────

    @Test fun closeYoutubeAndSpotify() = assertEquals(both, targets("ปิด YouTube กับ Spotify"))

    @Test fun closeBothWithTang() = assertEquals(both, targets("ปิดทั้ง youtube และ spotify"))

    @Test fun thaiSpellings() {
        assertEquals(setOf(CloseApps.YOUTUBE), targets("ปิดยูทูบ"))
        assertEquals(setOf(CloseApps.YOUTUBE), targets("ปิดแอปยูทูป"))
        assertEquals(setOf(CloseApps.SPOTIFY), targets("ปิดสปอติฟาย"))
        assertEquals(setOf(CloseApps.YOUTUBE), targets("ช่วยปิดยูทูบให้หน่อย"))
        assertEquals(setOf(CloseApps.YOUTUBE), targets("ออกจาก youtube"))
    }

    @Test fun bareCloseAppClosesBoth() {
        assertEquals(both, targets("ปิดแอป"))
        assertEquals(both, targets("ปิดแอพ"))
        assertEquals(both, targets("ปิด app"))
        assertEquals(both, targets("ปิดแอปเพลง"))
        assertEquals(both, targets("ปิดแอปทั้งหมด"))
        assertEquals(both, targets("ช่วยปิดแอปให้หน่อยครับ"))
        assertEquals(both, targets("ปิดแอปทั้งสองเลย"))
    }

    @Test fun closeBeatsStopInTheSameSentence() =
        assertEquals(setOf(CloseApps.YOUTUBE), targets("หยุดแล้วปิด youtube"))

    // ─── Must NOT be a close ─────────────────────────────────────────────────

    @Test fun openYoutubeIsNotClose() {
        assertSame(LocalIntercept.Intercept.None, LocalIntercept.match("เปิด youtube กรรมกรข่าว"))
        assertSame(LocalIntercept.Intercept.None, LocalIntercept.match("เปิดยูทูบเพลงสากล"))
        assertSame(LocalIntercept.Intercept.None, LocalIntercept.match("เปิด spotify"))
    }

    @Test fun closeThenOpenGoesToTheWebhook() =
        assertSame(LocalIntercept.Intercept.None, LocalIntercept.match("ปิดยูทูบแล้วเปิดเพลงใหม่"))

    @Test fun closeThenSwitchIsNotClose() {
        val i = LocalIntercept.match("ปิดสปอติฟายแล้วเปลี่ยนเป็นยูทูบ")
        assertTrue("got $i", i !is LocalIntercept.Intercept.CloseApps)
    }

    @Test fun fieldLogSwitchAppSentenceIsNotClose() {
        // Entry 1797507860159: "change from Spotify to YouTube" names both apps, closes neither.
        val i = LocalIntercept.match("เปลี่ยนจากเปิด spotify เป็นเปิด YouTube เพลง")
        assertTrue("got $i", i !is LocalIntercept.Intercept.CloseApps)
    }

    @Test fun stopMusicAndRadioStayStop() {
        assertSame(LocalIntercept.Intercept.Stop, LocalIntercept.match("ปิดเพลง"))
        assertSame(LocalIntercept.Intercept.Stop, LocalIntercept.match("ปิดวิทยุ"))
        assertSame(LocalIntercept.Intercept.Stop, LocalIntercept.match("หยุด"))
    }

    @Test fun playContinueStaysPlayContinue() {
        val i = LocalIntercept.match("เล่น youtube ต่อ")
        assertTrue("got $i", i is LocalIntercept.Intercept.PlayContinue)
    }

    @Test fun closeAppWithAnUnknownAppNameIsNotClose() {
        // Only YouTube and Spotify are ours to close; "ปิดแอปไลน์" names something else.
        assertSame(LocalIntercept.Intercept.None, LocalIntercept.match("ปิดแอปไลน์"))
    }

    @Test fun monitorModeChatIsNotClose() {
        // Entry 1797582138434 in the same log: "ปิดโหมด Monitor Mode …" is a chat question.
        val i = LocalIntercept.match("ปิดโหมด Monitor Mode ตอนนี้แซมเข้าใจตอนตั้งค่าหรือยัง")
        assertTrue("got $i", i !is LocalIntercept.Intercept.CloseApps)
    }
}
