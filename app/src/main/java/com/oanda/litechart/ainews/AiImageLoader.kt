package com.oanda.litechart.ainews

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Lightweight native asynchronous LRU image loader for TradingView idea chart thumbnails.
 * Zero extra dependencies. Enforces HTTPS-only URLs, 2 MB byte limit, and safe downsampling.
 */
object AiImageLoader {
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024 // 8 MB in-memory LRU
    private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024 // 2 MB per image
    private const val TARGET_MAX_WIDTH = 900

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val imageClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    fun load(
        scope: CoroutineScope,
        imageView: ImageView,
        rawUrl: String?,
        onError: (() -> Unit)? = null
    ) {
        val safeUrl = MarketTextUtils.sanitizeImageUrl(rawUrl)
        if (safeUrl == null) {
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            onError?.invoke()
            return
        }
        imageView.tag = safeUrl
        val cached = cache.get(safeUrl)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            return
        }
        imageView.setImageDrawable(null)
        imageView.visibility = View.VISIBLE
        scope.launch {
            val bmp = try {
                fetchBitmap(safeUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
            if (imageView.tag != safeUrl) return@launch
            if (bmp != null) {
                cache.put(safeUrl, bmp)
                imageView.setImageBitmap(bmp)
                imageView.visibility = View.VISIBLE
            } else {
                imageView.visibility = View.GONE
                onError?.invoke()
            }
        }
    }

    private suspend fun fetchBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .get()
            .addHeader("Accept", "image/*")
            .build()
        imageClient.awaitExecute(req).use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val body = resp.body ?: return@withContext null
            val cLen = body.contentLength()
            if (cLen > MAX_DOWNLOAD_BYTES) return@withContext null
            val bytes = body.byteStream().use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_DOWNLOAD_BYTES) return@withContext null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sample = 1
            while (bounds.outWidth / sample > TARGET_MAX_WIDTH) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        }
    }
}
