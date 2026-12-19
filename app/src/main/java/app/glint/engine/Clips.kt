package app.glint.engine

/** Times for clips, written the way video players show them: 1:05 or 1:02:03. */
object Clips {
    /** The yt-dlp --download-sections value for a clip, such as "*65-130". */
    fun section(start: Int, end: Int): String = "*$start-$end"

    fun format(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    /** Reads "75", "1:15" or "0:01:15"; null for anything else, such as "1:75". */
    fun parse(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.isEmpty() || parts.size > 3 || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.drop(1).any { it >= 60 }) return null
        return numbers.fold(0) { total, n -> total * 60 + n }
    }

    /** A clip within a video, or null when it is empty, reversed or the whole video. */
    fun clip(start: Int, end: Int, duration: Int): Pair<Int, Int>? {
        val from = start.coerceIn(0, duration)
        val to = end.coerceIn(0, duration)
        if (to <= from) return null
        if (from == 0 && to == duration) return null
        return from to to
    }

    /** A clip's share of a full download's size. */
    fun scaledSize(fullSize: Long, start: Int, end: Int, duration: Int): Long =
        if (duration <= 0) fullSize else fullSize * (end - start).coerceAtLeast(0) / duration

    /**
     * Options for the ffmpeg that downloads a clip. It writes how far it got to yt-dlp's output
     * once a second, which yt-dlp shows nothing of otherwise. A precise cut re-encodes the whole
     * clip, at the encoders' fast settings: H.264 (x264) at "veryfast", and VP9 (libvpx) in its
     * real-time mode, which on a phone is many times faster than its default. Each encoder
     * ignores the other's options.
     */
    fun ffmpegOptions(preciseCut: Boolean): String =
        listOfNotNull(
                "-progress pipe:1 -stats_period 1",
                "-preset veryfast -deadline realtime -cpu-used 8 -row-mt 1".takeIf { preciseCut },
            )
            .joinToString(" ")

    /**
     * How much of a clip of [clipSeconds] ffmpeg has written, from one line of its progress
     * report ("out_time_us=12345678"); null for any other line.
     */
    fun progress(line: String, clipSeconds: Int): Float? {
        val text = line.trim()
        if (text == "progress=end") return 1f
        val micros =
            when {
                text.startsWith("out_time_us=") -> text.removePrefix("out_time_us=")
                // An older name for the same number, also in microseconds.
                text.startsWith("out_time_ms=") -> text.removePrefix("out_time_ms=")
                else -> return null
            }.toLongOrNull() ?: return null
        if (clipSeconds <= 0 || micros < 0) return null
        return (micros / 1_000_000.0 / clipSeconds).toFloat().coerceIn(0f, 1f)
    }

    /** A speed the way yt-dlp writes it, such as "2.41MiB/s". */
    fun speed(bytesPerSecond: Double): String =
        when {
            bytesPerSecond >= 1024 * 1024 -> "%.2fMiB/s".format(java.util.Locale.ROOT, bytesPerSecond / (1024 * 1024))
            else -> "%.2fKiB/s".format(java.util.Locale.ROOT, bytesPerSecond.coerceAtLeast(0.0) / 1024)
        }
}

/**
 * Follows ffmpeg's progress report while it downloads one clip of [clipSeconds]: how much it has
 * written, how fast the video arrives, and how long is left. Times are in milliseconds.
 */
internal class ClipMeter(private val clipSeconds: Int, private val startedAt: Long) {
    /** The share of the clip written, once ffmpeg has said. */
    var fraction: Float? = null
        private set

    /** Such as "2.41MiB/s"; empty until known. */
    var speed: String = ""
        private set

    var etaSeconds: Long = -1
        private set

    private var writtenBytes = 0L
    private var lastBytes = 0L
    private var lastAt = startedAt
    private var bytesPerSecond = 0.0

    /**
     * Reads one line of yt-dlp's output. [bytesFetched] is how much of the video has arrived so
     * far, when known; otherwise the size ffmpeg has written stands in for it. True when the line
     * moved the clip on.
     */
    fun read(line: String, now: Long, bytesFetched: Long? = null): Boolean {
        val text = line.trim()
        if (text.startsWith("total_size=")) {
            text.removePrefix("total_size=").toLongOrNull()?.let { writtenBytes = it }
            return false
        }
        val progress = Clips.progress(text, clipSeconds) ?: return false
        fraction = progress
        val bytes = bytesFetched ?: writtenBytes
        val seconds = (now - lastAt) / 1000.0
        if (seconds >= 0.5) {
            val current = ((bytes - lastBytes) / seconds).coerceAtLeast(0.0)
            // Smoothed, so the number does not jump with every piece.
            bytesPerSecond = if (bytesPerSecond == 0.0) current else bytesPerSecond * 0.6 + current * 0.4
            lastBytes = bytes
            lastAt = now
            speed = if (bytesPerSecond > 0) Clips.speed(bytesPerSecond) else ""
        }
        val elapsed = (now - startedAt) / 1000.0
        etaSeconds = if (progress >= 0.01f && progress < 1f) kotlin.math.round(elapsed * (1 - progress) / progress).toLong() else -1
        return true
    }
}
