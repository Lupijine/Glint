package app.glint.engine

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A small web server on the phone that passes a site's video files to ffmpeg, fetching them from
 * the site a few megabytes at a time.
 *
 * yt-dlp downloads a clip with ffmpeg, and ffmpeg reads each file in one long request. YouTube
 * slows a long request down to about the speed of watching the video, so a few minutes of a long
 * video took minutes to arrive. yt-dlp's own downloads ask for 10 MB at a time, which YouTube
 * sends at full speed; the relay does the same for ffmpeg. ffmpeg asks the relay, on 127.0.0.1,
 * for the parts of a file it reads, and the relay fetches each part in pieces, two at once:
 * small pieces first, for the headers and indexes ffmpeg jumps between, then larger ones as it
 * reads on.
 *
 * Only the addresses given to [register] are served, each under a random name.
 */
internal class ClipRelay(
    private val fetcher: PieceFetcher = HttpPieceFetcher,
    private val firstPiece: Int = 256 * 1024,
    private val largestPiece: Int = 4 * 1024 * 1024,
    /** Pieces in flight at once; two keep the connection busy, and little is fetched past the clip. */
    private val piecesAtOnce: Int = 2,
    private val attempts: Int = 4,
    private val retryDelayMillis: Long = 1_000,
    private val log: (String) -> Unit = {},
) : Closeable {
    /** A file on a site, with the headers its requests need (such as cookies and the user agent). */
    class Source(val url: String, val headers: Map<String, String>)

    /** What one answer from the site said about the whole file. */
    class FileInfo(val size: Long, val type: String?)

    /** Fetches parts of files from their sites. */
    fun interface PieceFetcher {
        /**
         * Asks for bytes [from]..[to] of [source] and hands them to [sink] as they arrive. Returns
         * what the answer said about the whole file; the answer stops short at its end. Throws
         * when the site refuses or the connection breaks; what reached [sink] by then is kept.
         */
        fun fetch(source: Source, from: Long, to: Long, sink: (ByteArray, Int) -> Unit, stopped: () -> Boolean): FileInfo
    }

    /** The site answered with an error [code]. */
    class HttpStatus(val code: Int) : IOException("HTTP Error $code") {
        /** Asking again may help: the site is busy or had a moment's trouble. */
        val passing: Boolean
            get() = code == 408 || code == 429 || code >= 500
    }

    /** The site sends only whole files, so the relay cannot fetch parts of this one. */
    class NoRanges : IOException("The site does not send parts of files")

    private class Upstream(val source: Source) {
        @Volatile var info: FileInfo? = null
    }

    private class Piece(val bytes: ByteArray, val info: FileInfo)

    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val sources = ConcurrentHashMap<String, Upstream>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean(false)
    private val workers =
        Executors.newCachedThreadPool { task -> Thread(task, "clip-relay-piece").apply { isDaemon = true } }
    private val servedBytes = AtomicLong()

    @Volatile private var firstFailure: String? = null

    /** Bytes handed to ffmpeg so far, for showing the download's speed. */
    val bytesServed: Long
        get() = servedBytes.get()

    /**
     * Why a file stopped part way: a piece ffmpeg was waiting for could not be fetched, even after
     * asking again. ffmpeg then ends the clip early and still reports success, so the download
     * must be treated as failed. Null when nothing went wrong.
     */
    val failure: String?
        get() = firstFailure

    init {
        thread(name = "clip-relay", isDaemon = true) {
            while (!closed.get()) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                clients += socket
                thread(name = "clip-relay-request", isDaemon = true) {
                    try {
                        serve(socket)
                    } catch (_: Exception) {
                        // ffmpeg went away or sent nothing; on Android an error left to end a
                        // thread would close the whole app.
                    } finally {
                        clients -= socket
                        runCatching { socket.close() }
                    }
                }
            }
        }
    }

    /** The address ffmpeg can read [source] from. */
    fun register(source: Source): String {
        val name = UUID.randomUUID().toString().replace("-", "")
        sources[name] = Upstream(source)
        return "http://127.0.0.1:${server.localPort}/$name"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        workers.shutdownNow()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 30_000
        val request = RelayRequest.read(socket.getInputStream()) ?: return
        val output = socket.getOutputStream()
        fun answer(status: String) {
            output.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            output.flush()
        }
        val upstream = sources[request.name] ?: return answer("404 Not Found")
        if (request.method != "GET" && request.method != "HEAD") return answer("405 Method Not Allowed")
        val stopped = AtomicBoolean(false)
        try {
            // The first answer from the site tells the file's size, which ffmpeg needs first.
            var first: Piece? = null
            var info = upstream.info
            if (info == null) {
                val from = request.start ?: 0
                first =
                    try {
                        fetchPiece(upstream, from, from + firstPiece - 1, stopped::get)
                    } catch (error: IOException) {
                        // ffmpeg cannot open the file, so yt-dlp downloads the clip its usual way.
                        log("The relay could not start a file: ${describe(error)}")
                        return answer("502 Bad Gateway")
                    }
                info = first.info
            }
            val size = info.size
            val range = RelayRequest.range(request, size) ?: run {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }
            if (first != null && range.first != (request.start ?: 0)) first = null
            val head = buildString {
                append(if (request.hasRange) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${info.type ?: "application/octet-stream"}\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (request.hasRange) append("Content-Range: bytes ${range.first}-${range.last}/$size\r\n")
                append("Content-Length: ${range.last - range.first + 1}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(head.toByteArray())
            output.flush()
            if (request.method == "HEAD") return
            send(socket, upstream, range, first, stopped)
        } finally {
            stopped.set(true)
        }
    }

    /** Sends [range] of the file to ffmpeg, fetching the next pieces while it reads. */
    private fun send(socket: Socket, upstream: Upstream, range: LongRange, first: Piece?, stopped: AtomicBoolean) {
        val output = socket.getOutputStream()
        val queue = ArrayDeque<Pair<Long, Future<Piece>>>()
        var next = range.first
        var pieceSize = firstPiece.toLong()
        if (first != null) {
            val wanted = range.last - range.first + 1
            val length = minOf(first.bytes.size.toLong(), wanted).toInt()
            if (!write(output, first.bytes, length)) return
            next += length
            pieceSize = minOf(pieceSize * 2, largestPiece.toLong())
            // The site's file ended before the size it gave.
            if (length < wanted && first.bytes.size < minOf(firstPiece.toLong(), first.info.size - range.first)) return
        }
        try {
            while (true) {
                while (queue.size < piecesAtOnce && next <= range.last && !closed.get()) {
                    val from = next
                    val to = minOf(range.last, from + pieceSize - 1)
                    queue.addLast(to - from + 1 to workers.submit<Piece> { fetchPiece(upstream, from, to, stopped::get) })
                    next = to + 1
                    pieceSize = minOf(pieceSize * 2, largestPiece.toLong())
                }
                val (expected, future) = queue.removeFirstOrNull() ?: return
                val piece =
                    try {
                        future.get()
                    } catch (error: ExecutionException) {
                        val cause = error.cause ?: error
                        // ffmpeg may have moved on to another part of the file meanwhile.
                        if (!stopped.get() && !closed.get() && isListening(socket)) {
                            if (firstFailure == null) firstFailure = "The site stopped sending the clip: ${cause.message}"
                            log("The relay could not fetch a piece: ${describe(cause)}")
                        }
                        return
                    }
                if (!write(output, piece.bytes, piece.bytes.size)) return
                // The site's file ended before the size it gave.
                if (piece.bytes.size < expected) return
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            stopped.set(true)
            queue.forEach { (_, future) -> future.cancel(true) }
        }
    }

    /** An error in words that never hold an address: the relay's log stays free of them. */
    private fun describe(error: Throwable): String =
        if (error is HttpStatus) "HTTP ${error.code}" else error.javaClass.simpleName

    /** False when ffmpeg closed the connection: it has what it needed, or reads elsewhere now. */
    private fun write(output: java.io.OutputStream, bytes: ByteArray, length: Int): Boolean =
        try {
            output.write(bytes, 0, length)
            output.flush()
            servedBytes.addAndGet(length.toLong())
            true
        } catch (_: IOException) {
            false
        }

    /** Whether ffmpeg is still waiting on [socket]; it sends nothing after its request. */
    private fun isListening(socket: Socket): Boolean =
        try {
            socket.soTimeout = 1
            socket.getInputStream().read() != -1
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: IOException) {
            false
        }

    /**
     * Fetches bytes [from]..[to], asking again where a connection broke, up to [attempts] times
     * with a growing pause. The piece is shorter when the file ends before [to].
     */
    private fun fetchPiece(upstream: Upstream, from: Long, to: Long, stopped: () -> Boolean): Piece {
        val known = upstream.info?.size
        val last = if (known != null) minOf(to, known - 1) else to
        require(last >= from) { "Nothing to fetch" }
        val bytes = ByteArray((last - from + 1).toInt())
        var have = 0
        var info: FileInfo? = upstream.info
        var failures = 0
        while (have < bytes.size) {
            if (stopped() || closed.get()) throw InterruptedIOException("Stopped")
            val before = have
            try {
                info =
                    fetcher.fetch(upstream.source, from + have, last, { chunk, count ->
                        val length = minOf(count, bytes.size - have)
                        System.arraycopy(chunk, 0, bytes, have, length)
                        have += length
                    }, stopped)
                upstream.info = upstream.info ?: info
                // The file ends here.
                if (from + have >= info.size) break
                if (have == before) throw IOException("The site sent nothing")
            } catch (error: HttpStatus) {
                if (!error.passing || ++failures >= attempts) throw error
                pause(failures)
            } catch (error: NoRanges) {
                throw error
            } catch (error: InterruptedIOException) {
                throw error
            } catch (error: IOException) {
                // Progress made before the break counts as a fresh start.
                if (have > before) failures = 0
                if (++failures >= attempts) throw error
                pause(failures)
            }
        }
        val whole = info ?: throw IOException("The site sent nothing")
        return Piece(if (have == bytes.size) bytes else bytes.copyOf(have), whole)
    }

    private fun pause(failures: Int) {
        try {
            Thread.sleep(retryDelayMillis shl (failures - 1).coerceAtMost(4))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Stopped")
        }
    }

    companion object {
        /**
         * Whether clips can go through the relay. With a proxy set, yt-dlp tells ffmpeg to use it
         * for every address, and the proxy cannot reach the phone's own 127.0.0.1.
         */
        fun usable(settings: GlintSettings): Boolean = settings.proxy.isBlank()
    }
}

/** Fetches parts of files with the phone's own HTTPS connections, which are kept open and reused. */
internal object HttpPieceFetcher : ClipRelay.PieceFetcher {
    override fun fetch(
        source: ClipRelay.Source,
        from: Long,
        to: Long,
        sink: (ByteArray, Int) -> Unit,
        stopped: () -> Boolean,
    ): ClipRelay.FileInfo {
        val connection = URL(source.url).openConnection() as HttpURLConnection
        var reusable = false
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            source.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.setRequestProperty("Range", "bytes=$from-$to")
            // Android asks for compressed answers otherwise, and a part of a compressed answer is
            // not that part of the file.
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code == 200) throw ClipRelay.NoRanges()
            if (code != 206) throw ClipRelay.HttpStatus(code)
            val range = RelayRequest.contentRange(connection.getHeaderField("Content-Range"))
            if (range == null || range.first != from) throw ClipRelay.NoRanges()
            val info = ClipRelay.FileInfo(range.size, connection.contentType)
            connection.inputStream.use { input -> copy(input, range.last - range.first + 1, sink, stopped) }
            reusable = true
            return info
        } finally {
            // A connection read to its end goes back to the pool for the next piece.
            if (!reusable) connection.disconnect()
        }
    }

    private fun copy(input: InputStream, length: Long, sink: (ByteArray, Int) -> Unit, stopped: () -> Boolean) {
        val buffer = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            if (stopped()) throw InterruptedIOException("Stopped")
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw IOException("The connection closed early")
            sink(buffer, read)
            left -= read
        }
    }
}

/** ffmpeg's requests to the relay, and the sites' answers, read without any Android parts. */
internal object RelayRequest {
    private const val MaxHead = 32 * 1024

    class Request(val method: String, val name: String, val hasRange: Boolean, val start: Long?, val end: Long?, val suffix: Long?)

    /** A Content-Range answer: bytes [first]..[last] of a file of [size] bytes. */
    class ContentRange(val first: Long, val last: Long, val size: Long)

    /** Reads one request's first line and headers; null when it is not one. */
    fun read(input: InputStream): Request? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || head.length >= MaxHead) return null
            head.append(byte.toChar())
        }
        return parse(head.toString())
    }

    fun parse(head: String): Request? {
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size < 2) return null
        val name = parts[1].substringAfter('/').substringBefore('?').substringBefore('/')
        val range =
            lines.drop(1).firstOrNull { it.substringBefore(':').trim().equals("Range", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
        val match = range?.let { Regex("""^bytes=(\d*)-(\d*)$""").find(it.trim()) }
        val start = match?.groupValues?.get(1)?.toLongOrNull()
        val end = match?.groupValues?.get(2)?.toLongOrNull()
        // "bytes=-500" asks for the last 500 bytes.
        val suffix = if (match != null && start == null) end else null
        return Request(
            method = parts[0].uppercase(),
            name = name,
            hasRange = match != null,
            start = if (suffix != null) null else start,
            end = if (suffix != null) null else end,
            suffix = suffix,
        )
    }

    /** The bytes a request asks for in a file of [size] bytes; null when they are past its end. */
    fun range(request: Request, size: Long): LongRange? {
        if (size <= 0) return null
        if (request.suffix != null) {
            if (request.suffix <= 0) return null
            return maxOf(0, size - request.suffix)..(size - 1)
        }
        val first = request.start ?: 0
        val last = minOf(request.end ?: (size - 1), size - 1)
        if (first >= size || last < first) return null
        return first..last
    }

    /** Reads "bytes 0-262143/450364712"; null for anything else, such as an unknown size. */
    fun contentRange(header: String?): ContentRange? {
        val match = Regex("""^bytes\s+(\d+)-(\d+)/(\d+)$""").find(header?.trim() ?: return null) ?: return null
        val (first, last, size) = match.destructured
        val range = ContentRange(first.toLong(), last.toLong(), size.toLong())
        return range.takeIf { it.first <= it.last && it.last < it.size }
    }
}
