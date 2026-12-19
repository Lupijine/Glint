package app.glint.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayInfoTest {
    private val details =
        """
        {"id": "abc", "title": "A long video", "webpage_url": "https://www.youtube.com/watch?v=abc",
         "http_headers": {"User-Agent": "Root agent"},
         "formats": [
          {"format_id": "140", "protocol": "https", "url": "https://rr1.googlevideo.com/audio?x=1",
           "http_headers": {"User-Agent": "UA", "Accept": "*/*", "Range": "bytes=0-"},
           "cookies": "SID=abc; Domain=.googlevideo.com; Path=/; Secure; Expires=1900000000; HSID=def; Domain=.googlevideo.com"},
          {"format_id": "137", "protocol": "https", "url": "https://rr1.googlevideo.com/video?x=2"},
          {"format_id": "96", "protocol": "m3u8_native", "url": "https://manifest.googlevideo.com/index.m3u8"},
          {"format_id": "dash", "protocol": "http_dash_segments", "url": "https://example.com/manifest.mpd",
           "fragments": [{"url": "https://example.com/1.m4s"}]},
          {"format_id": "plain", "protocol": "http", "url": "http://example.com/plain.mp4"}
         ],
         "requested_formats": [
          {"format_id": "137", "protocol": "https", "url": "https://rr1.googlevideo.com/video?x=2"},
          {"format_id": "140", "protocol": "https", "url": "https://rr1.googlevideo.com/audio?x=1"}
         ]}
        """

    @Test
    fun `plain https files point at the relay, and streams in pieces are left alone`() {
        val registered = mutableListOf<ClipRelay.Source>()
        val rewritten =
            RelayInfo.rewrite("WARNING: something\n$details") { source ->
                registered += source
                "http://127.0.0.1:1234/r${registered.size}"
            }!!
        val root = JSONObject(rewritten)
        val formats = root.getJSONArray("formats")

        assertEquals("http://127.0.0.1:1234/r1", formats.getJSONObject(0).getString("url"))
        assertEquals("http://127.0.0.1:1234/r2", formats.getJSONObject(1).getString("url"))
        assertEquals("https://manifest.googlevideo.com/index.m3u8", formats.getJSONObject(2).getString("url"))
        assertEquals("https://example.com/manifest.mpd", formats.getJSONObject(3).getString("url"))
        // Android does not allow plain http, so those stay with ffmpeg.
        assertEquals("http://example.com/plain.mp4", formats.getJSONObject(4).getString("url"))
        // The same address is registered once.
        assertEquals(2, registered.size)
        val requested = root.getJSONArray("requested_formats")
        assertEquals("http://127.0.0.1:1234/r2", requested.getJSONObject(0).getString("url"))
        assertEquals("http://127.0.0.1:1234/r1", requested.getJSONObject(1).getString("url"))
        assertEquals("A long video", root.getString("title"))

        val audio = registered.first()
        assertEquals("https://rr1.googlevideo.com/audio?x=1", audio.url)
        assertEquals("UA", audio.headers["User-Agent"])
        assertEquals("*/*", audio.headers["Accept"])
        assertFalse(audio.headers.containsKey("Range"))
        assertEquals("SID=abc; HSID=def", audio.headers["Cookie"])
        // Without headers of its own, a file gets the video's.
        assertEquals("Root agent", registered[1].headers["User-Agent"])
    }

    @Test
    fun `a single file at the top is relayed too`() {
        val single = """{"id": "x", "title": "T", "protocol": "https", "url": "https://cdn.example.com/v.mp4", "ext": "mp4"}"""
        val rewritten = RelayInfo.rewrite(single) { "http://127.0.0.1:1/a" }!!

        assertEquals("http://127.0.0.1:1/a", JSONObject(rewritten).getString("url"))
    }

    @Test
    fun `playlists and videos with nothing to relay are left to yt-dlp`() {
        assertNull(RelayInfo.rewrite("""{"_type": "playlist", "entries": []}""") { "x" })
        assertNull(RelayInfo.rewrite("""{"id": "x", "formats": [{"protocol": "m3u8", "url": "https://a/b.m3u8"}]}""") { "x" })
        assertNull(RelayInfo.rewrite("not json") { "x" })
        assertNull(RelayInfo.rewrite("") { "x" })
    }

    @Test
    fun `cookies keep their names and values only`() {
        assertEquals("a=1; b=2", RelayInfo.cookieHeader("a=1; Domain=.x.com; Path=/; Secure; HttpOnly; b=2; Expires=5"))
        assertNull(RelayInfo.cookieHeader(""))
        assertNull(RelayInfo.cookieHeader("Domain=.x.com; Secure"))
    }
}

class ClipProgressTest {
    @Test
    fun `ffmpeg reports how far it got, and a precise cut encodes at speed`() {
        val plain = Clips.ffmpegOptions(preciseCut = false)
        assertTrue(plain.startsWith("-progress pipe:1"))
        assertFalse("-preset" in plain)
        val precise = Clips.ffmpegOptions(preciseCut = true)
        assertTrue("-preset veryfast" in precise)
        assertTrue("-deadline realtime" in precise)
    }

    @Test
    fun `progress lines become a share of the clip`() {
        assertEquals(0.5f, Clips.progress("out_time_us=30000000", 60)!!, 0.0001f)
        assertEquals(0.25f, Clips.progress("out_time_ms=15000000", 60)!!, 0.0001f)
        assertEquals(1f, Clips.progress("out_time_us=90000000", 60)!!, 0.0001f)
        assertEquals(1f, Clips.progress("progress=end", 60)!!, 0.0001f)
        assertNull(Clips.progress("out_time_us=N/A", 60))
        assertNull(Clips.progress("[download] Destination: x.mp4", 60))
        assertNull(Clips.progress("frame=120", 60))
    }

    @Test
    fun `the meter shows the share, the speed and the time left`() {
        val meter = ClipMeter(clipSeconds = 100, startedAt = 0)

        assertFalse(meter.read("total_size=1000", now = 0))
        assertTrue(meter.read("out_time_us=10000000", now = 1_000, bytesFetched = 2 * 1024 * 1024))
        assertEquals(0.1f, meter.fraction!!, 0.0001f)
        assertEquals("2.00MiB/s", meter.speed)
        // A tenth in one second: nine more seconds.
        assertEquals(9L, meter.etaSeconds)

        // Without the relay, the size ffmpeg wrote stands in.
        val written = ClipMeter(clipSeconds = 10, startedAt = 0)
        written.read("total_size=524288", now = 0)
        written.read("out_time_us=5000000", now = 1_000)
        assertEquals("512.00KiB/s", written.speed)
        assertTrue(written.read("progress=end", now = 2_000))
        assertEquals(-1L, written.etaSeconds)
    }

    @Test
    fun `a clip's download passes ffmpeg its options`() {
        val item =
            DownloadItem(id = "1", url = "u", type = MediaType.Video, formatSelector = "b", sectionStart = 5, sectionEnd = 65)
        fun args(i: DownloadItem) = DownloadArgs.download(i, GlintSettings(), "/h", "/t", "/m", "o", null, "en")

        val plain = args(item)
        assertEquals("ffmpeg_o:" + Clips.ffmpegOptions(false), plain[plain.indexOf("--downloader-args") + 1])
        val precise = args(item.copy(preciseCut = true))
        assertEquals("ffmpeg_o:" + Clips.ffmpegOptions(true), precise[precise.indexOf("--downloader-args") + 1])
        assertFalse("--downloader-args" in args(item.copy(sectionStart = null, sectionEnd = null)))
    }
}
