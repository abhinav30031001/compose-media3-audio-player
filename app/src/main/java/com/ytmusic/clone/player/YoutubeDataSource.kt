package com.ytmusic.clone.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.ytmusic.clone.data.network.PolicyScope
import com.ytmusic.clone.data.network.UrlPolicy
import com.ytmusic.clone.data.network.YoutubeRequests
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.io.InputStream

class YtHttpException(val code: Int) : IOException("HTTP $code")

/**
 * ExoPlayer data source that fetches YouTube streams with YoutubeRequests (open-ended GET at
 * byte 0, no forced chunk Range headers). Transparently resumes brief mid-stream TCP drops from
 * the last received byte while letting HTTP errors (403/410/etc.) propagate immediately.
 */
class YoutubeDataSource(
    private val client: OkHttpClient,
    private val userAgent: String? = null
) : BaseDataSource(true) {

    companion object {
        private const val MAX_RESUME_RETRIES = 2
        private const val MAX_200_SKIP_BYTES = 32L * 1024L * 1024L
    }

    class Factory(
        private val client: OkHttpClient,
        private val userAgent: String? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = YoutubeDataSource(client, userAgent)
    }

    private var response: Response? = null
    private var stream: InputStream? = null
    private var currentUri: Uri? = null
    private var currentPos: Long = 0L
    private var requestedEndExclusive: Long = C.LENGTH_UNSET.toLong()
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        UrlPolicy.verifyOrThrow(dataSpec.uri.toString(), PolicyScope.STREAM)
        transferInitializing(dataSpec)

        val unset = C.LENGTH_UNSET.toLong()
        currentPos = dataSpec.position.coerceAtLeast(0L)
        requestedEndExclusive = if (dataSpec.length != unset && dataSpec.length >= 0L) {
            currentPos + dataSpec.length
        } else {
            unset
        }
        bytesRemaining = dataSpec.length

        openConnection(currentPos, requestLength())
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    private fun requestLength(): Long {
        val unset = C.LENGTH_UNSET.toLong()
        return if (requestedEndExclusive == unset) {
            unset
        } else {
            (requestedEndExclusive - currentPos).coerceAtLeast(0L)
        }
    }

    @Throws(IOException::class)
    private fun openConnection(position: Long, length: Long) {
        closeCurrentStreamOnly()
        val uriStr = currentUri?.toString() ?: throw IOException("Missing stream URI")
        UrlPolicy.verifyOrThrow(uriStr, PolicyScope.STREAM)

        val unset = C.LENGTH_UNSET.toLong()
        val request = YoutubeRequests.build(
            url = uriStr,
            position = position,
            length = length,
            userAgent = userAgent
        )
        val resp = client.newCall(request).execute()
        response = resp

        if (resp.code == 416) {
            resp.close()
            response = null
            bytesRemaining = 0L
            return
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            response = null
            throw YtHttpException(code)
        }

        val body = resp.body ?: run {
            closeCurrentStreamOnly()
            throw IOException("Empty response body")
        }
        val input = body.byteStream()
        stream = input

        // Server ignored the range and sent the whole file: skip to the wanted position (capped at 32 MB).
        var skipped = 0L
        if (resp.code == 200 && position > 0L) {
            if (position > MAX_200_SKIP_BYTES) {
                closeCurrentStreamOnly()
                throw IOException("Server ignored Range header for high offset ($position bytes)")
            }
            val discardBuffer = ByteArray(8192)
            while (skipped < position) {
                val needed = position - skipped
                val toRead = minOf(discardBuffer.size.toLong(), needed).toInt()
                val n = input.read(discardBuffer, 0, toRead)
                if (n == -1) break
                skipped += n
            }
        }

        if (bytesRemaining == unset) {
            val cr = resp.header("Content-Range")
            val total = cr?.substringAfterLast('/')?.trim()?.toLongOrNull()
            val contentLength = body.contentLength()
            bytesRemaining = when {
                total != null && total > currentPos -> total - currentPos
                length != unset -> length
                resp.code == 200 && contentLength >= 0L -> (contentLength - skipped).coerceAtLeast(0L)
                contentLength >= 0L -> contentLength
                else -> unset
            }
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val unset = C.LENGTH_UNSET.toLong()
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        var attempt = 0
        while (true) {
            val input = stream ?: return C.RESULT_END_OF_INPUT
            val toRead = if (bytesRemaining == unset) length else minOf(length.toLong(), bytesRemaining).toInt()
            try {
                val n = input.read(buffer, offset, toRead)
                if (n == -1) {
                    // Cleanly report end of input rather than throwing fatal EOFException
                    return C.RESULT_END_OF_INPUT
                }
                currentPos += n
                if (bytesRemaining != unset) bytesRemaining = (bytesRemaining - n).coerceAtLeast(0L)
                bytesTransferred(n)
                return n
            } catch (e: YtHttpException) {
                throw e
            } catch (e: IOException) {
                if (attempt < MAX_RESUME_RETRIES && opened && currentPos > 0L) {
                    attempt++
                    val remLen = requestLength()
                    if (remLen == 0L) return C.RESULT_END_OF_INPUT
                    openConnection(currentPos, remLen)
                    continue
                }
                throw e
            }
        }
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    private fun closeCurrentStreamOnly() {
        try { stream?.close() } catch (_: Exception) {}
        try { response?.close() } catch (_: Exception) {}
        stream = null
        response = null
    }

    override fun close() {
        currentUri = null
        closeCurrentStreamOnly()
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
