package dev.overlaycontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkTest {
    @Test fun stripsTrackingParams() {
        // the exact strings the share sheets produced on the tablet (devlog 03)
        assertEquals("https://youtube.com/watch?v=WPWQ_2w0MeA", cleanLink("https://youtube.com/watch?v=WPWQ_2w0MeA&si=P6ykVLPAic-iZmLg"))
        assertEquals("https://tver.jp/episodes/ep83er3x1k", cleanLink("https://tver.jp/episodes/ep83er3x1k?utm_medium=share"))
    }

    @Test fun findsLinkInsideSharedText() {
        assertEquals("https://youtu.be/abc", cleanLink("これ見て https://youtu.be/abc?si=x 面白い"))
    }

    @Test fun primeVideoTitle() {
        // the share text Prime Video produced on the Pixel (devlog 35)
        val shared = "やあ、サンタクロースと魔法の袋を観ているよ。Prime Videoを今すぐチェックする\n" +
            "https://watch.amazon.de/detail?gti=amzn1.dv.gti.5d090e46-35fd-455a-97b6-a67d32d1cdea&ref_=atv_dp_share_mv&r=web"
        assertEquals("https://watch.amazon.de/watch?gti=amzn1.dv.gti.5d090e46-35fd-455a-97b6-a67d32d1cdea", cleanLink(shared))
        assertEquals("https://app.primevideo.com/watch?gti=amzn1.dv.gti.5d090e46-35fd-455a-97b6-a67d32d1cdea",
            cleanLink("https://app.primevideo.com/watch?ref_=x&gti=amzn1.dv.gti.5d090e46-35fd-455a-97b6-a67d32d1cdea"))
    }

    @Test fun primeVideoOnlyTitles() {
        assertNull(cleanLink("https://app.primevideo.com/settings"))                       // settings
        assertNull(cleanLink("https://app.primevideo.com/inboundReturn?x=1"))              // payment return
        assertNull(cleanLink("https://app.primevideo.com/detail"))                         // no title
        assertNull(cleanLink("https://app.primevideo.com/detail?gti=amzn1.dv.gti.x%26y"))  // not a title id
        assertNull(cleanLink("https://www.amazon.de/detail?gti=amzn1.dv.gti.5d090e46-35fd-455a-97b6-a67d32d1cdea")) // store host
    }

    @Test fun disneyPlusTitle() {
        val shared = "\nDisney+の「ポケモンアニメ「薄明の翼」」がおすすめなので、チェックしてみてください。 \n\nhttps://www.disneyplus.com/browse/entity-d484ebe2-e47d-490c-b284-547f429484a7?sharesource=Android"
        assertEquals("https://www.disneyplus.com/browse/entity-d484ebe2-e47d-490c-b284-547f429484a7", cleanLink(shared))
        assertNull(cleanLink("https://www.disneyplus.com/account"))                       // not a title
        assertNull(cleanLink("https://www.disneyplus.com/browse/entity-x"))              // not an id
        assertNull(cleanLink("https://disneyplus.com/browse/entity-d484ebe2-e47d-490c-b284-547f429484a7")) // other host
    }

    @Test fun rejectsEverythingElse() {
        assertNull(cleanLink("http://tver.jp/episodes/x"))              // not https
        assertNull(cleanLink("https://tver.jp.evil.example/episodes/x")) // look-alike host
        assertNull(cleanLink("https://evil@tver.jp/episodes/x"))         // userinfo
        assertNull(cleanLink("https://tver.jp:8443/episodes/x"))         // explicit port
        assertNull(cleanLink("intent://tver.jp#Intent;end"))
        assertNull(cleanLink("no link here"))
    }
}
