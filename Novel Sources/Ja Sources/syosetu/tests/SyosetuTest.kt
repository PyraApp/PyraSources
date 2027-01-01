package com.pyramanga.tests.syosetu

import com.pyramanga.app.domain.source.NovelBlock
import com.pyramanga.app.domain.source.kit.NovelMarkup
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class SyosetuTest {
    @Test fun `chapter markup becomes clean blocks`() {
        val body = Jsoup.parse("""<div class="p-novel__text"><p id="L1">（露天の串焼きが食べたいなあ）</p><p><br></p><p><ruby>猫猫<rp>（</rp><rt>マオマオ</rt><rp>）</rp></ruby>は溜息をついた。</p>
            <p>◇◇◇</p><h3>二</h3><script>track()</script><p style="display:none">copied from a site</p><img src="https://a.b/i.png"></div>""", "https://a.b/").body()
        assertEquals(listOf(NovelBlock.Paragraph("（露天の串焼きが食べたいなあ）"), NovelBlock.Paragraph("猫猫（マオマオ）は溜息をついた。"), NovelBlock.Break,
            NovelBlock.Heading("二"), NovelBlock.Illustration("https://a.b/i.png")), NovelMarkup.blocks(body))
    }
}
