package app.glint.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryPickTest {
    @Test
    fun `a post's files are listed in order, with a picture of each`() {
        val post =
            """[
              [2, {"category": "instagram", "description": "Three at the sea"}],
              [3, "https://scontent.cdninstagram.com/1.jpg?a=1", {"extension": "jpg", "num": 1, "display_url": "https://scontent.cdninstagram.com/1.jpg?a=1"}],
              [3, "https://scontent.cdninstagram.com/2.mp4?a=2", {"extension": "mp4", "num": 2, "display_url": "https://scontent.cdninstagram.com/2-cover.jpg"}],
              [3, "https://scontent.cdninstagram.com/3.webp", {"extension": "webp", "num": 3}]
            ]"""
        val listing = GalleryDlOutput.listing(post, "", 0, limit = 100)

        assertEquals(
            listOf(
                GalleryEntry(1, "https://scontent.cdninstagram.com/1.jpg?a=1", video = false, picture = true),
                GalleryEntry(2, "https://scontent.cdninstagram.com/2-cover.jpg", video = true, picture = false),
                GalleryEntry(3, "https://scontent.cdninstagram.com/3.webp", video = false, picture = true),
            ),
            listing.entries,
        )
    }

    @Test
    fun `files are picked one by one only within one post read whole`() {
        fun file(n: Int) = """[3, "https://i.example.com/$n.jpg", {"extension": "jpg"}]"""

        // A profile: gallery-dl counts again in each post, so its positions would pick wrongly.
        val profile = "[" + listOf("""[2, {}]""", file(1), file(2), """[2, {}]""", file(3)).joinToString(",") + "]"
        assertTrue(GalleryDlOutput.listing(profile, "", 0, 100).entries.isEmpty())

        // A link to another site's post that gallery-dl could not follow.
        val queued = "[" + listOf("""[2, {}]""", file(1), """[6, "https://elsewhere.example/x", {}]""").joinToString(",") + "]"
        assertTrue(GalleryDlOutput.listing(queued, "", 0, 100).entries.isEmpty())

        // More files than were counted.
        val long = "[" + (listOf("""[2, {}]""") + (1..4).map(::file)).joinToString(",") + "]"
        assertTrue(GalleryDlOutput.listing(long, "", 0, limit = 3).entries.isEmpty())

        // A single file has nothing to pick from.
        val one = "[" + listOf("""[2, {}]""", file(1)).joinToString(",") + "]"
        assertTrue(GalleryDlOutput.listing(one, "", 0, 100).entries.isEmpty())

        val two = "[" + listOf("""[2, {}]""", file(1), file(2)).joinToString(",") + "]"
        assertEquals(2, GalleryDlOutput.listing(two, "", 0, 100).entries.size)
    }

    @Test
    fun `picked files become gallery-dl's range`() {
        assertEquals("3", GalleryPick.range(listOf(3), 10))
        assertEquals("1-3,5,7-8", GalleryPick.range(listOf(8, 1, 2, 3, 5, 7, 3), 10))
        // Everything needs no range; nothing is not a download.
        assertEquals("", GalleryPick.range((1..4).toList(), 4))
        assertNull(GalleryPick.range(emptyList(), 4))
        assertEquals("2", GalleryPick.range(listOf(2, 9), 4))

        assertTrue(GalleryPick.isRange("2"))
        assertTrue(GalleryPick.isRange("1-3,5"))
        assertFalse(GalleryPick.isRange(""))
        assertFalse(GalleryPick.isRange("1;rm"))
        assertFalse(GalleryPick.isRange("best"))
    }

    @Test
    fun `gallery-dl gets the range of the picked files`() {
        val picked = GalleryDlOutput.arguments(File("/d"), null, GlintSettings(), File("/f"), range = "2,4")
        assertEquals("2,4", picked[picked.indexOf("--range") + 1])
        assertFalse("--range" in GalleryDlOutput.arguments(File("/d"), null, GlintSettings(), File("/f")))
        // A yt-dlp format selector is never taken for a range.
        assertFalse("--range" in GalleryDlOutput.arguments(File("/d"), null, GlintSettings(), File("/f"), range = "bv*+ba/b"))
    }

    @Test
    fun `an Instagram link can point to one picture of a post`() {
        assertEquals(3, GalleryPick.instagramIndex("https://www.instagram.com/p/ABCdef123/?img_index=3"))
        assertEquals(2, GalleryPick.instagramIndex("https://instagram.com/p/ABCdef123/?igsh=x&img_index=2"))
        assertNull(GalleryPick.instagramIndex("https://www.instagram.com/p/ABCdef123/"))
        assertNull(GalleryPick.instagramIndex("https://www.instagram.com/p/ABCdef123/?img_index=0"))
        assertNull(GalleryPick.instagramIndex("https://example.com/p/x/?img_index=3"))
    }
}
