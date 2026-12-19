package app.glint.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipRelayTest {
    private val file = Random(7).nextBytes(100_000)

    /**
     * A site that sends parts of [file], noting each request; [trouble] can make a request fail,
     * given where it starts and how many times that place was asked for.
     */
    private class Site(val file: ByteArray, val trouble: (from: Long, times: Int) -> IOException? = { _, _ -> null }) :
        ClipRelay.PieceFetcher {
        val asked: MutableList<LongRange> = Collections.synchronizedList(mutableListOf())
        private val times = java.util.concurrent.ConcurrentHashMap<Long, AtomicInteger>()

        override fun fetch(
            source: ClipRelay.Source,
            from: Long,
            to: Long,
            sink: (ByteArray, Int) -> Unit,
            stopped: () -> Boolean,
        ): ClipRelay.FileInfo {
            asked += from..to
            trouble(from, times.getOrPut(from) { AtomicInteger() }.incrementAndGet())?.let { throw it }
            if (from >= file.size) throw ClipRelay.HttpStatus(416)
            val last = minOf(to, file.size - 1L)
            val part = file.copyOfRange(from.toInt(), last.toInt() + 1)
            // In two halves, as a network delivers.
            val half = part.size / 2
            sink(part.copyOfRange(0, half), half)
            sink(part.copyOfRange(half, part.size), part.size - half)
            return ClipRelay.FileInfo(file.size.toLong(), "video/mp4")
        }
    }

    private class Answer(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun ask(address: String, range: String? = null, method: String = "GET"): Answer {
        // Straight to the phone's own address, past any proxy the test machine has.
        val connection = URL(address).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = method
        range?.let { connection.setRequestProperty("Range", it) }
        try {
            val code = connection.responseCode
            val body = (if (code < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
            val headers =
                connection.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString(",") }
                    .mapKeys { it.key.lowercase() }
            return Answer(code, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun relay(site: Site, largestPiece: Int = 8192) =
        ClipRelay(site, firstPiece = 1024, largestPiece = largestPiece, piecesAtOnce = 3, attempts = 3, retryDelayMillis = 1)

    @Test
    fun `the whole file arrives in pieces no larger than the largest`() {
        val site = Site(file)
        relay(site).use { relay ->
            val answer = ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap())))

            assertEquals(200, answer.code)
            assertEquals("100000", answer.headers["content-length"])
            assertEquals("bytes", answer.headers["accept-ranges"])
            assertArrayEquals(file, answer.body)
            assertTrue(site.asked.all { it.last - it.first + 1 <= 8192 })
            // Small pieces first, for headers ffmpeg reads and leaves.
            assertEquals(0L..1023L, site.asked.first())
            assertEquals(file.size.toLong(), relay.bytesServed)
            assertNull(relay.failure)
        }
    }

    @Test
    fun `a part of the file is sent as asked`() {
        relay(Site(file)).use { relay ->
            val address = relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap()))

            val rest = ask(address, "bytes=40000-")
            assertEquals(206, rest.code)
            assertEquals("bytes 40000-99999/100000", rest.headers["content-range"])
            assertArrayEquals(file.copyOfRange(40_000, 100_000), rest.body)

            val middle = ask(address, "bytes=100-199")
            assertEquals("bytes 100-199/100000", middle.headers["content-range"])
            assertArrayEquals(file.copyOfRange(100, 200), middle.body)

            val end = ask(address, "bytes=-10")
            assertArrayEquals(file.copyOfRange(99_990, 100_000), end.body)

            assertEquals(416, ask(address, "bytes=100000-").code)
            assertEquals(404, ask(address.substringBeforeLast('/') + "/unknown").code)
        }
    }

    @Test
    fun `a request for the headers only gets no body`() {
        relay(Site(file)).use { relay ->
            val answer = ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap())), method = "HEAD")

            assertEquals(200, answer.code)
            assertEquals("100000", answer.headers["content-length"])
            assertEquals(0, answer.body.size)
        }
    }

    @Test
    fun `a piece that failed once is asked for again`() {
        val site = Site(file) { from, times -> if (from == 3072L && times < 3) IOException("Connection reset") else null }
        relay(site).use { relay ->
            val answer = ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap())))

            assertArrayEquals(file, answer.body)
            assertNull(relay.failure)
            assertTrue(site.asked.count { it.first == 3072L } >= 2)
        }
    }

    @Test
    fun `a file the site stops sending part way is cut short, and the relay says why`() {
        val site = Site(file) { from, _ -> if (from >= 50_000) IOException("Connection reset") else null }
        relay(site).use { relay ->
            val answer = runCatching { ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap()))) }

            // The answer ends before its promised length.
            assertTrue(answer.isFailure || answer.getOrThrow().body.size < file.size)
            assertNotNull(relay.failure)
            assertTrue(relay.failure!!.contains("Connection reset"))
        }
    }

    @Test
    fun `a site that refuses at once leaves the clip to yt-dlp's usual download`() {
        val site = Site(file) { _, _ -> ClipRelay.NoRanges() }
        relay(site).use { relay ->
            val answer = ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap())))

            assertEquals(502, answer.code)
            // Not a failure of the clip: ffmpeg could not start, so yt-dlp reads the link again.
            assertNull(relay.failure)
        }
    }

    @Test
    fun `a forbidden file is not asked for again`() {
        val site = Site(file) { _, _ -> ClipRelay.HttpStatus(403) }
        relay(site).use { relay ->
            ask(relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap())))

            assertEquals(1, site.asked.size)
        }
    }

    @Test
    fun `ffmpeg leaving early or sending nonsense never ends a thread with an error`() {
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            relay(Site(file)).use { relay ->
                val address = relay.register(ClipRelay.Source("https://site/video.mp4", emptyMap()))
                val port = address.substringAfter("127.0.0.1:").substringBefore('/').toInt()
                val name = address.substringAfterLast('/')
                // Reads a little and hangs up, as ffmpeg does when it jumps to another part.
                java.net.Socket("127.0.0.1", port).use { socket ->
                    socket.getOutputStream().write("GET /$name HTTP/1.1\r\nRange: bytes=0-\r\n\r\n".toByteArray())
                    socket.getInputStream().read(ByteArray(100))
                }
                // Not a request at all, and a request for nothing the relay has.
                java.net.Socket("127.0.0.1", port).use { it.getOutputStream().write("hello\r\n\r\n".toByteArray()) }
                java.net.Socket("127.0.0.1", port).use { it.getOutputStream().write("GET /nothing HTTP/1.1\r\n\r\n".toByteArray()) }
                Thread.sleep(300)
                assertNull(relay.failure)
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertTrue(uncaught.toString(), uncaught.isEmpty())
    }

    @Test
    fun `requests and answers are read`() {
        val request = RelayRequest.parse("GET /abc123 HTTP/1.1\r\nHost: 127.0.0.1\r\nrange: bytes=500-\r\n\r\n")!!
        assertEquals("GET", request.method)
        assertEquals("abc123", request.name)
        assertTrue(request.hasRange)
        assertEquals(500L..999L, RelayRequest.range(request, 1000))
        assertNull(RelayRequest.range(request, 500))

        val plain = RelayRequest.parse("GET /abc HTTP/1.1\r\n\r\n")!!
        assertEquals(0L..999L, RelayRequest.range(plain, 1000))

        val suffix = RelayRequest.parse("GET /abc HTTP/1.1\r\nRange: bytes=-100\r\n\r\n")!!
        assertEquals(900L..999L, RelayRequest.range(suffix, 1000))

        val closed = RelayRequest.parse("GET /abc HTTP/1.1\r\nRange: bytes=10-5000\r\n\r\n")!!
        assertEquals(10L..999L, RelayRequest.range(closed, 1000))

        val range = RelayRequest.contentRange("bytes 0-262143/450364712")!!
        assertEquals(0L, range.first)
        assertEquals(262_143L, range.last)
        assertEquals(450_364_712L, range.size)
        assertNull(RelayRequest.contentRange("bytes 0-99/*"))
        assertNull(RelayRequest.contentRange(null))
    }

    @Test
    fun `clips go through the relay unless a proxy is set`() {
        assertTrue(ClipRelay.usable(GlintSettings()))
        assertEquals(false, ClipRelay.usable(GlintSettings(proxy = "socks5://127.0.0.1:9050")))
    }
}
