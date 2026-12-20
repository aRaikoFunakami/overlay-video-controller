package dev.overlaycontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Strings taken from the UI dumps in devlog/assets/ui-dumps.
class CardsTest {
    @Test fun youtubeVideoAndShort() {
        assertEquals(
            Card(YOUTUBE, "【生活体験 三島×新幹線通勤】静岡・三島暮らしはどんな感じ？"),
            classifyCard(YOUTUBE, "【生活体験 三島×新幹線通勤】静岡・三島暮らしはどんな感じ？ - 35 分 30 秒 - チャンネル「ミノ【都市巡りと街歩き】」に移動します - ミノ【都市巡りと街歩き】 - 17万回視聴 - 5 日前 - 動画を再生", emptyList()))
        assertEquals(
            Card(YOUTUBE, "審判1人のひいきに引っ張られない採点の仕組み"),
            classifyCard(YOUTUBE, "審判1人のひいきに引っ張られない採点の仕組み, 58万回視聴 - ショート動画を再生", emptyList()))
    }

    @Test fun youtubeNonCards() {
        assertNull(classifyCard(YOUTUBE, "その他の操作", emptyList()))
        assertNull(classifyCard(YOUTUBE, "共有", emptyList()))
        assertNull(classifyCard(YOUTUBE, "動画を再生", emptyList())) // player play button (found on device, devlog 09)
        assertNull(classifyCard(YOUTUBE, null, emptyList()))
    }

    @Test fun tverEpisodeCard() {
        assertEquals(
            Card(TVER, "名探偵津田 第5話〜海を渡った漢と血塗られたごいごいすー〜 2HSP"),
            classifyCard(TVER, null, listOf("1", "名探偵津田 第5話〜海を渡った漢と血塗られたごいごいすー〜 2HSP", "水曜日のダウンタウン", "名探偵津田 第5話〜海を渡った漢と血塗られたごいごいすー〜 2HSP", "12/16(水)放送 TBS")))
    }

    @Test fun tverSeriesPageRows() { // devlog/assets/ui-dumps/tver_series_page.xml
        assertEquals(
            Card(TVER, "“板挟み”日本どう生き残る？大国の暴走を大激論"),
            classifyCard(TVER, null, listOf("“板挟み”日本どう生き残る？大国の暴走を大激論", "“板挟み”日本どう生き残る？大国の暴走を大激論", "12/13(日)放送", "終了まで1週間以上", "メニュー")))
        // streaming-only episodes have no broadcast date
        assertEquals(
            Card(TVER, "【古市憲寿の辛口ダメ出し！？】"),
            classifyCard(TVER, null, listOf("【古市憲寿の辛口ダメ出し！？】", "12/21(月)17:59 終了", "メニュー")))
        assertEquals(
            Card(TVER, "【もし委員会で映画を作るなら】"),
            classifyCard(TVER, null, listOf("【もし委員会で映画を作るなら】", "終了まで1週間以上", "メニュー")))
        assertNull(classifyCard(TVER, null, listOf("並び替え", "並び順")))
    }

    @Test fun tverNonCards() {
        assertNull(classifyCard(TVER, null, listOf("VIVANT", "VIVANT")))        // series card
        assertNull(classifyCard(TVER, null, listOf("バラエティランキング")))
        assertNull(classifyCard("com.example.other", "x - 動画を再生", emptyList()))
    }

    @Test fun labelMatchesTitleWhateverTheSpaces() {
        // the card label the Pixel sent and the title the Galaxy's player had (devlog 26)
        val label = "周防有希 グッドモーニング マイブラザー Good morning my brother Yuki【Alya Sometimes Hides Her Feelings In Russian】"
        val title = "周防有希 グッドモーニング マイブラザー\u3000Good morning my brother Yuki【Alya Sometimes Hides Her Feelings In Russian】"
        assertEquals(true, label.squash().contains(title.squash()))
    }

    @Test fun disneyPlayButtonsAndEpisodes() {
        assertEquals(Card(DISNEY, "シーズン1 第1話 手紙"),
            classifyCard(DISNEY, "シーズン1、第1話、手紙。, 時間 7分。, ポケモンリーグの大ファンである少年ジョンとトミーの元に…", emptyList()))
        assertEquals(Card(DISNEY, "続きから再生"), classifyCard(DISNEY, null, listOf("続きから再生")))
        assertEquals(Card(DISNEY, "最初から再生"), classifyCard(DISNEY, null, listOf("最初から再生")))
        assertNull(classifyCard(DISNEY, "ライオン・キング, 年齢制限：G, 公開年：1994年。", emptyList())) // opens a title page
        assertNull(classifyCard(DISNEY, "シェア", emptyList()))
    }

    @Test fun disneyEpisodeToPress() {
        assertEquals("シーズン1、第1話", disneyEpisode("シーズン1、第1話、手紙。, 時間 7分。, …"))
        assertEquals("シーズン1、第5話", disneyEpisode("シーズン1、第5話「秘書」"))
        assertEquals("シーズン2、第10話", disneyEpisode("シーズン2、第10話、x。"))
        assertEquals("シーズン1、第2話", disneyEpisode("S1：第2話「修行」")) // the player's subtitle (devlog 46)
        assertNull(disneyEpisode("ホーム・アローン"))
        assertNull(disneyEpisode(null))
    }
}
