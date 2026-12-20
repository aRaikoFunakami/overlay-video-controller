package dev.overlaycontroller

const val TVER = "jp.hamitv.hamiand1"
const val YOUTUBE = "com.google.android.youtube"
const val DISNEY = "com.disney.disneyplus"
val TARGET_APPS = setOf(TVER, YOUTUBE, DISNEY)
/** Apps whose media session takes seekTo and reports the real position: synchronized playback and the control bar (devlog 41). */
val PLAYERS = setOf(YOUTUBE, DISNEY)

/** A content card the user can play; [title] is for the chooser only. */
data class Card(val app: String, val title: String)

// ponytail: matches the Japanese UI only (devlog 02). Other locales need their own phrases.
// An episode shows a broadcast date ("12/16(水)放送") or, for streaming-only episodes, its availability
// ("終了まで1週間以上", "12/21(月)17:59 終了"). Series cards show neither.
private val TVER_EPISODE = Regex("""\d{1,2}/\d{1,2}\(.\)(放送|\d{1,2}:\d{2} 終了)|^終了まで""")

/**
 * Decides whether a clickable node is a playable card.
 * [desc] is the node's content description, [texts] the text / descriptions of the node and its descendants.
 */
fun classifyCard(app: String, desc: String?, texts: List<String>): Card? = when (app) {
    // "タイトル - 16 分 55 秒 - チャンネル… - 動画を再生" / "タイトル, 57万回視聴 - ショート動画を再生"
    // The player's own play button is also "動画を再生", so require the " - " separated card format.
    YOUTUBE -> desc?.takeIf { it.endsWith("動画を再生") && " - " in it }
        ?.let { Card(app, it.substringBefore(" - ").substringBeforeLast(", ")) }
    // Series cards (title only) open a series page, not a player.
    TVER -> if (texts.any { TVER_EPISODE.containsMatchIn(it) })
        Card(app, texts.first { it.toIntOrNull() == null }) else null
    // Disney+ (devlog 42): only what starts playback on a title page, an episode row ("シーズン1、第1話、手紙。, 時間 7分。…")
    // or the page's play buttons. Cards elsewhere open a title page, not a player.
    DISNEY -> DISNEY_EPISODE.find(desc.orEmpty())?.let { m -> Card(app, "シーズン${m.groupValues[1]} 第${m.groupValues[2]}話 ${m.groupValues[3]}") }
        ?: texts.firstOrNull { it in DISNEY_PLAY }?.let { Card(app, it) }
    else -> null
}

private val DISNEY_EPISODE = Regex("""^シーズン(\d+)、第(\d+)話、([^。]+)。""")
val DISNEY_PLAY = setOf("PLAY", "再生", "続きから再生", "最初から再生")

/**
 * "シーズン1、第5話" from an episode row ("シーズン1、第5話、手紙。…") or a series page's next-up line ("シーズン1、第5話「秘書」"):
 * the episode the peer presses (devlog 43). Not the play button itself: its 続きから再生 follows each device's own progress.
 */
fun disneyEpisode(desc: String?): String? = desc?.let { d ->
    Regex("^シーズン\\d+、第\\d+話").find(d)?.value
        ?: DISNEY_SUBTITLE.find(d)?.let { "シーズン${it.groupValues[1]}、第${it.groupValues[2]}話" } // the player's subtitle
}

/** The player's subtitle in its media session ("S1：第2話「修行」", devlog 46). Movies have none. */
private val DISNEY_SUBTITLE = Regex("^S(\\d+)：第(\\d+)話")
