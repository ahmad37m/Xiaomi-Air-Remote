package com.xiaomi.airremote

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Pure, unit-testable logic for resumable file transfer and the
 * persistent mirror frame stream. No Android dependency.
 *
 * Resume contract (both directions): the receiver keeps the bytes
 * received so far in a private partial file keyed by
 * (name, total size, SHA-256). A retry declares the offset it
 * already holds; the sender streams only the remainder. The file
 * is published (made visible / replacing any existing file) only
 * after the full size AND the SHA-256 of the assembled bytes match,
 * so an interrupted transfer can never corrupt an existing file.
 */
object TransferLogic {

    /** Hard cap mirrored from the companion (2 GiB). */
    const val MAX_FILE_BYTES: Long = 2L * 1024 * 1024 * 1024

    /** Largest single mirror JPEG frame accepted on the stream. */
    const val MAX_FRAME_BYTES: Int = 8 * 1024 * 1024

    /** Partial files older than this are abandoned and deleted. */
    const val PARTIAL_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    fun isSha256Hex(value: String?): Boolean =
        value != null && value.length == 64 &&
            value.all { it in '0'..'9' || it in 'a'..'f' }

    /**
     * Offset a receiver may resume from: the partial length, but
     * only when it is a strict prefix of the declared total. A
     * partial that is longer than the total (file changed) or a
     * negative/implausible total restarts from zero.
     */
    fun resumeOffset(partialBytes: Long, totalBytes: Long): Long = when {
        totalBytes <= 0 || totalBytes > MAX_FILE_BYTES -> 0L
        partialBytes < 0 || partialBytes > totalBytes -> 0L
        else -> partialBytes
    }

    /** Bytes still to stream for [offset] of [totalBytes]. */
    fun remainingBytes(offset: Long, totalBytes: Long): Long =
        if (offset in 0..totalBytes) totalBytes - offset else -1L

    /**
     * A chunk request is coherent only when its declared length is
     * exactly the remainder. Anything else is rejected before a
     * single byte is appended, so a confused retry cannot splice
     * wrong bytes into the partial.
     */
    fun isCoherentChunk(offset: Long, totalBytes: Long, chunkBytes: Long): Boolean =
        totalBytes in 1..MAX_FILE_BYTES &&
            offset in 0..totalBytes &&
            chunkBytes == totalBytes - offset

    /** True when an assembled file may replace/become the final file. */
    fun isComplete(
        assembledBytes: Long, totalBytes: Long,
        assembledSha256: String?, expectedSha256: String?
    ): Boolean =
        totalBytes > 0 && assembledBytes == totalBytes &&
            isSha256Hex(expectedSha256) &&
            assembledSha256 == expectedSha256

    fun isStalePartial(lastModifiedMs: Long, nowMs: Long): Boolean =
        lastModifiedMs <= 0 || nowMs - lastModifiedMs > PARTIAL_TTL_MS

    /**
     * Stable private key for one partial file. Includes the content
     * hash, so a different file that reuses a name never resumes
     * onto the wrong bytes.
     */
    fun partialKey(name: String, totalBytes: Long, sha256: String): String =
        sha256Hex("$name\n$totalBytes\n$sha256".toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Streaming SHA-256; the caller keeps ownership of [input]. */
    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Skip exactly [bytes] (the already-received prefix) from a
     * freshly opened source stream. Returns false when the source
     * ends early, i.e. it no longer matches the declared size.
     */
    fun skipFully(input: InputStream, bytes: Long): Boolean {
        var left = bytes
        val buffer = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) return false
                left -= n
            }
        }
        return true
    }

    // ---- Persistent mirror framing: 4-byte big-endian length + JPEG ----

    fun frameHeader(length: Int): ByteArray {
        require(length in 1..MAX_FRAME_BYTES) { "frame length out of range" }
        return byteArrayOf(
            (length ushr 24).toByte(), (length ushr 16).toByte(),
            (length ushr 8).toByte(), length.toByte()
        )
    }

    /** Parsed header, or null when the length is implausible. */
    fun frameLength(header: ByteArray): Int? {
        if (header.size < 4) return null
        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        return if (length in 1..MAX_FRAME_BYTES) length else null
    }

    fun writeFrame(output: OutputStream, jpeg: ByteArray) {
        output.write(frameHeader(jpeg.size))
        output.write(jpeg)
        output.flush()
    }

    /**
     * Read one frame, or null on clean end-of-stream / truncation /
     * implausible length. Never allocates beyond [MAX_FRAME_BYTES].
     */
    fun readFrame(input: InputStream): ByteArray? {
        val header = ByteArray(4)
        if (!readFully(input, header)) return null
        val length = frameLength(header) ?: return null
        val frame = ByteArray(length)
        return if (readFully(input, frame)) frame else null
    }

    fun readFully(input: InputStream, target: ByteArray): Boolean {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    // ---- Signed-material builders (must match the companion) ----

    /**
     * v2 signature material binds the resume parameters into the
     * existing HMAC request signature, so offset/size/hash cannot be
     * tampered with in transit. Legacy requests (no resume headers)
     * keep signing the bare file name exactly as before.
     */
    fun uploadMaterial(name: String, offset: Long, total: Long, sha256: String): String =
        "v2\n$name\n$offset\n$total\n$sha256"

    fun uploadStatusMaterial(name: String, total: Long, sha256: String): String =
        "v2\n$name\n$total\n$sha256"

    fun downloadMaterial(name: String, offset: Long): String =
        "v2\n$name\n$offset"
}

/**
 * Reference counting for the shared Wi-Fi lock: the lock is held
 * while at least one transfer/stream is active and released when
 * the last one ends, whichever order they finish in. Pure logic;
 * [WifiLockGuard] supplies the Android lock itself.
 */
class LockRefCounter {
    private var count = 0

    /** Returns true when this acquire must take the underlying lock. */
    @Synchronized
    fun acquire(): Boolean {
        count++
        return count == 1
    }

    /** Returns true when this release must drop the underlying lock. */
    @Synchronized
    fun release(): Boolean {
        if (count <= 0) return false
        count--
        return count == 0
    }

    @Synchronized
    fun active(): Int = count
}
