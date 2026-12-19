// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.graphics.*
import android.text.Spanned
import android.text.style.*
import com.bookedos.reader.data.*
import com.bookedos.reader.engine.epub.Opf
import com.bookedos.reader.ui.CoverTone
import com.bookedos.reader.ui.SynopsisText
import java.io.IOException
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryLookupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dune = LookupKey("9780441172719", "Dune", "Frank Herbert")
    private val edition =
        """{"results":[{"kind":"ebook","trackId":42,"trackName":"Dune","artistName":"Frank Herbert","description":"<b>A desert.</b>","userRatingCount":123,"averageUserRating":4.5}]}"""
    private val feed =
        """{"feed":{"entry":[{"author":{"name":{"label":"Jo"}},"im:rating":{"label":"4"},"content":{"label":"Wonderfully paced."},"updated":{"label":"2026-01-01T00:00:00Z"}},{"im:rating":{"label":"8"}},{"id":{"label":"11"}}]}}"""

    @Test
    fun validatesAndConvertsIsbnWithoutSendingArbitraryIdentifiers() {
        assertEquals(
            dune,
            LookupKey.from(listOf("urn:uuid:1", "urn:isbn:0-441-17271-7"), dune.title, dune.author),
        )
        assertEquals(dune, LookupKey.from(listOf("978-0-441-17271-9"), dune.title, dune.author))
        assertNull(LookupKey.from(listOf("9780441172715", "urn:uuid:1234"), "Private filename", ""))
    }

    @Test
    fun isbnFirstThenActualWrittenReviewsAndDurableCache() {
        val requests = mutableListOf<String>()
        var time = 1000L
        val lookup =
            BookLookup(
                tmp.root,
                { url ->
                    requests += url
                    JSONObject(if ("lookup?" in url) edition else feed)
                },
                { time },
            )
        val info = lookup.fetch(dune, true) { true }
        assertEquals(2, requests.size)
        assertTrue(requests.first().contains("isbn=9780441172719"))
        assertTrue(requests.none { "Frank" in it || "Dune" in it })
        assertTrue(requests.last().contains("id=42/"))
        assertEquals("Wonderfully paced.", info.reviews.single().body)
        assertEquals("Jo", info.reviews.single().writer)
        assertEquals("2026-01-01", info.reviews.single().date)
        assertEquals(123, info.ratings)
        assertTrue(lookup.cached(dune)!!.fresh)
        time += 8 * 86400000L
        val offline = BookLookup(tmp.root, { throw IOException() }, { time })
        assertFalse(offline.cached(dune)!!.fresh)
        assertEquals(info, offline.cached(dune)!!.info)
        val stale = offline.fetch(dune, true) { true }
        assertTrue(stale.unavailable)
        assertEquals(info.reviews, stale.reviews)
        assertNull(offline.cached(dune.copy(author = "Other Author")))
    }

    @Test
    fun searchesByTitleAndAuthorWhenIsbnMisses() {
        val urls = mutableListOf<String>()
        val lookup =
            BookLookup(
                tmp.root,
                { url ->
                    urls += url
                    JSONObject(
                        when {
                            "/lookup?" in url -> """{"results":[]}"""
                            "/search?" in url -> edition
                            else -> feed
                        }
                    )
                },
            )
        val info = lookup.fetch(dune, true) { true }
        assertEquals(3, urls.size)
        assertTrue(urls[1].contains("term=Dune+Frank+Herbert"))
        assertEquals("Apple Books", info.source)
    }

    @Test
    fun rejectsWrongAuthorAndOtherVolumesAndFallsBackToCatalog() {
        val key = dune.copy(isbn = null)
        val lookup =
            BookLookup(
                tmp.root,
                { url ->
                    JSONObject(
                        when {
                            "itunes" in url ->
                                """{"results":[{"kind":"ebook","trackId":42,"trackName":"Dune","artistName":"Wrong Writer"},{"kind":"ebook","trackId":43,"trackName":"Dune: Another Volume","artistName":"Frank Herbert"}]}"""
                            "search.json" in url ->
                                """{"docs":[{"key":"/works/OL123W","title":"Dune","author_name":["Herbert, Frank"],"ratings_count":23,"ratings_average":4.2}]}"""
                            else -> """{"description":{"value":"A synopsis."}}"""
                        }
                    )
                },
            )
        val info = lookup.fetch(key, true) { true }
        assertEquals("Open Library", info.source)
        assertEquals("A synopsis.", info.synopsis)
        assertEquals(23, info.ratings)
        assertTrue(info.reviews.isEmpty())
    }

    @Test
    fun badResponsesNeverInventReviews() {
        val lookup =
            BookLookup(
                tmp.root,
                { url ->
                    JSONObject(if ("/lookup?" in url) edition else """{"error":"No service"}""")
                },
            )
        val info = lookup.fetch(dune, true) { true }
        assertTrue(info.unavailable)
        assertTrue(info.reviews.isEmpty())
        assertEquals(123, info.ratings)
        assertFalse(lookup.cached(dune)!!.fresh)
    }

    @Test
    fun leavingAboutCancelsRemainingRequests() {
        var count = 0
        val lookup =
            BookLookup(
                tmp.root,
                {
                    count++
                    JSONObject(edition)
                },
            )
        assertThrows(InterruptedException::class.java) { lookup.fetch(dune, true) { count == 0 } }
        assertEquals(1, count)
        assertNull(lookup.cached(dune))
    }

    @Test
    fun nestedOrEscapedDescriptionsKeepEmphasisWithoutActiveContent() {
        val text =
            """<p>One <i>two</i>.</p><p>Three &amp; four <b>bold</b>.</p><a href="https://example.org">label</a><script>alert(1)</script><img src="https://example.org/track"/><ol><li>A</li><li>B</li></ol>"""
        for (source in
            listOf(
                text,
                "<![CDATA[$text]]>",
                text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"),
            )) {
            val packageText =
                """<package><metadata><dc:description>$source</dc:description></metadata><manifest/><spine/></package>"""
            val synopsis = Opf.parse(packageText, "a.opf").metadata.synopsis
            val rendered = SynopsisText.format(synopsis) as Spanned
            assertTrue(rendered.toString(), rendered.contains("One two.\nThree & four bold."))
            assertTrue(rendered.contains("label"))
            assertTrue(rendered.contains("1.") && rendered.contains("2."))
            assertFalse(rendered.contains("alert"))
            assertEquals(0, rendered.getSpans(0, rendered.length, URLSpan::class.java).size)
            assertEquals(0, rendered.getSpans(0, rendered.length, ImageSpan::class.java).size)
            assertEquals(
                setOf(Typeface.BOLD, Typeface.ITALIC),
                rendered
                    .getSpans(0, rendered.length, StyleSpan::class.java)
                    .map { it.style }
                    .toSet(),
            )
        }
    }

    @Test
    fun shadowLiftPreservesEndpointsAndOriginalArtwork() {
        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(32, 32, 32))
        bmp.setPixel(0, 0, Color.BLACK)
        bmp.setPixel(1, 0, Color.WHITE)
        val ink = CoverTone.forInk(bmp)
        assertNotSame(bmp, ink)
        assertEquals(Color.BLACK, ink.getPixel(0, 0))
        assertEquals(Color.WHITE, ink.getPixel(1, 0))
        assertEquals(32, Color.red(bmp.getPixel(9, 9)))
        assertTrue(Color.red(ink.getPixel(9, 9)) in 50..65)
        val light = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        light.eraseColor(Color.LTGRAY)
        assertSame(light, CoverTone.forInk(light))
    }
}
