package com.pyramanga.tests.royalroad

import com.pyramanga.app.domain.model.MangaSortOrder
import com.pyramanga.sources.royalroad.RoyalRoadSource
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class RoyalRoadTest {
    @Test fun `the title is read from its heading and not from the cover link`() = runBlocking {
        val page = """<div class="fiction-list"><div class="fiction-list-item"><figure><a href="/fiction/21/a-work"><img src="https://a.b/c.jpg"></a></figure>
            <h2 class="fiction-title"><a href="/fiction/21/a-work">A Work</a></h2><span class="label">ONGOING</span></div></div>"""
        val client = OkHttpClient.Builder().addInterceptor { Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(page.toResponseBody()).build() }.build()
        val work = RoyalRoadSource(client).browseManga(1, MangaSortOrder.POPULAR).items.single()
        assertEquals("21", work.id); assertEquals("A Work", work.title); assertEquals("https://a.b/c.jpg", work.coverUrl)
    }
}
