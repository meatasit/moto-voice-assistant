package com.moto.voice.media

/**
 * v1.4.14 — the pure half of "ปิดแอป" / "ปิด YouTube" / "ปิด Spotify".
 *
 * Field log 1797900533372 (v1.4.13, 11–21 Dec) split every locked YouTube open by what YouTube
 * was doing when we fired:
 *
 * | prior session at fire time | opens | confirmed |
 * |---|---|---|
 * | playing                    | 8     | 7 (+1 right clip loaded, not playing) |
 * | none (cold)                | 5     | 3      |
 * | stopped / paused / error   | 6     | 0      |
 *
 * The rider's own answer to the bottom row is to "close YouTube and Spotify and start again",
 * i.e. turn a stopped warm target into a cold one. He already tried it by voice twice (entries
 * 1796990070128 "ปิด app youtube" and 1797507978177 "ปิด spotify"), and both went to the webhook,
 * came back `action=stop`, and only PAUSED the apps while Javis said "ปิดยูทูบให้แล้วค่ะ".
 *
 * Android 14+ does not let one app force-stop another: `killBackgroundProcesses` only reaches
 * the caller's own processes since API 34, and there is no other public route. What we CAN do
 * is the thing a rider does with his thumb: stop the player and dismiss its media notification,
 * after which a media app normally releases its session. [MediaOrchestrator.closeApps] does
 * that and then checks whether the session is really gone, so the spoken line and the debug
 * log both say what actually happened — never "closed" for an app that is still holding on.
 *
 * v1.4.15 — field log 1797909160842 disproved the "normally releases its session" part. Five
 * app closes across four commands (YouTube 3, Spotify 2) all ended
 * `closeApp→sessionStill(<state>)(notifLeft=0)`: the notification was dismissed every time
 * and the session stayed listed every time. So the command stops both apps and says it could
 * not close them, which is true. A cold start still needs the rider's thumb (swipe the app
 * away, or Force stop). The locked opens that depended on it are handled in
 * [MediaOrchestrator.pausedPriorAction] instead.
 */
object CloseApps {

    const val YOUTUBE = "youtube"
    const val SPOTIFY = "spotify"

    /** What one target app ended as. */
    enum class Outcome {
        /** No session before we started, none after. Nothing to close. */
        NotRunning,
        /** Had a session, and it is gone from the active list after stop + dismiss. */
        Gone,
        /** A session is still listed afterwards (stopped, or it came back by itself). */
        StillThere,
    }

    /** Which line the pipeline speaks. */
    enum class Line { Done, NothingOpen, Partial, NoPermission }

    /** The result of one close op. [outcomes] is keyed by package name, in command order. */
    data class Report(val outcomes: Map<String, Outcome>, val hasPermission: Boolean)

    fun outcome(hadSession: Boolean, hasSessionAfter: Boolean): Outcome = when {
        hasSessionAfter -> Outcome.StillThere
        hadSession -> Outcome.Gone
        else -> Outcome.NotRunning
    }

    fun lineFor(report: Report): Line = when {
        !report.hasPermission -> Line.NoPermission
        report.outcomes.values.any { it == Outcome.StillThere } -> Line.Partial
        report.outcomes.values.all { it == Outcome.NotRunning } -> Line.NothingOpen
        else -> Line.Done
    }

    /** Op-log name for an outcome, e.g. `closeApp→sessionGone`. */
    fun opName(outcome: Outcome, stateAfter: String?): String = when (outcome) {
        Outcome.NotRunning -> "closeApp→notRunning"
        Outcome.Gone -> "closeApp→sessionGone"
        Outcome.StillThere -> "closeApp→sessionStill(${stateAfter ?: "no_state"})"
    }

    /** Package names for the intercept's target names, YouTube first. */
    fun packagesFor(targets: Set<String>): List<String> = buildList {
        if (YOUTUBE in targets) add(MediaSessions.YOUTUBE_PKG)
        if (SPOTIFY in targets) add(MediaOrchestrator.SPOTIFY_PKG)
    }

    /** Thai names for TTS: "ยูทูบ", "สปอติฟาย", "ยูทูบกับสปอติฟาย". */
    fun spokenNames(pkgs: Collection<String>): String =
        pkgs.mapNotNull {
            when (it) {
                MediaSessions.YOUTUBE_PKG -> "ยูทูบ"
                MediaOrchestrator.SPOTIFY_PKG -> "สปอติฟาย"
                else -> null
            }
        }.joinToString("กับ")

    /** Packages whose session is still there, for the [Line.Partial] line. */
    fun stillThere(report: Report): List<String> =
        report.outcomes.filterValues { it == Outcome.StillThere }.keys.toList()
}
