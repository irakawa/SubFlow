package com.subflow.utils

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import okhttp3.Request

/**
 * OpenSubtitles hash over HTTP Range requests, no full download.
 * hash = fileSize + uint64 sum of first 64KB + uint64 sum of last 64KB.
 */
object HashUtils {

    private const val CHUNK = 65536L

    data class RemoteHash(val hash: String, val size: Long)

    suspend fun computeFromHttp(url: String): RemoteHash? =
        try {
            val size = contentLength(url)
            if (size == null || size < CHUNK * 2) null
            else {
                val head = rangeBytes(url, 0, CHUNK - 1)
                val tail = head?.let { rangeBytes(url, size - CHUNK, size - 1) }
                if (head == null || tail == null) null
                else RemoteHash("%016x".format(size + sumChunk(head) + sumChunk(tail)), size)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    private fun sumChunk(bytes: ByteArray): Long {
        var sum = 0L
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        while (buf.remaining() >= 8) {
            sum += buf.long
        }
        return sum
    }

    private suspend fun contentLength(url: String): Long? {
        val req = Request.Builder().url(url).head()
            .header("User-Agent", Net.USER_AGENT).build()
        return Net.execute(req) { resp ->
            if (!resp.isSuccessful) null else resp.header("Content-Length")?.toLongOrNull()
        }
    }

    private suspend fun rangeBytes(url: String, from: Long, to: Long): ByteArray? {
        val req = Request.Builder().url(url)
            .header("Range", "bytes=$from-$to")
            .header("User-Agent", Net.USER_AGENT)
            .build()
        val wanted = (to - from + 1).toInt()
        return Net.execute(req) { resp ->
            // must be 206. a 200 means Range was ignored and we'd pull the whole file
            if (resp.code != 206) return@execute null
            val input = resp.body?.byteStream() ?: return@execute null
            val bytes = ByteArray(wanted)
            var off = 0
            input.use {
                while (off < wanted) {
                    val n = it.read(bytes, off, wanted - off)
                    if (n < 0) break
                    off += n
                }
            }
            if (off == wanted) bytes else null
        }
    }
}
