package com.oanda.litechart.ainews

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Lightweight native asynchronous image loader with 8 MB RAM LRU + 24 MB disk cache.
 * Zero external libraries. HTTPS-only, 2 MB byte limit, safe downsampling, placeholder support.
 */
object AiImageLoader {
    private const val MAX_RAM_BYTES = 8 * 1024 * 1024
    private const val MAX_DISK_BYTES = 24L * 1024L * 1024L
    private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024
    private const val TARGET_MAX_WIDTH = 960
    private val placeholder = ColorDrawable(Color.parseColor("#182231"))

    @Volatile private var diskDir: File? = null

    private val ramCache = object : LruCache<String, Bitmap>(MAX_RAM_BYTES) {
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

    fun init(context: Context) {
        if (diskDir == null) {
            synchronized(this) {
                if (diskDir == null) {
                    diskDir = File(context.applicationContext.cacheDir, "ai_img_cache").apply {
                        if (!exists()) mkdirs()
                    }
                }
            }
        }
    }

    fun load(
        scope: CoroutineScope,
        imageView: ImageView,
        rawUrl: String?,
        onError: (() -> Unit)? = null
    ) {
        val safeUrl = MarketTextUtils.sanitizeImageUrl(rawUrl)
        if (safeUrl == null) {
            imageView.tag = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            onError?.invoke()
            return
        }
        imageView.tag = safeUrl
        val cached = ramCache.get(safeUrl)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            return
        }
        imageView.setImageDrawable(placeholder)
        imageView.visibility = View.VISIBLE
        scope.launch {
            val bmp = try {
                loadFromDiskOrNetwork(safeUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
            if (imageView.tag != safeUrl) return@launch
            if (bmp != null) {
                ramCache.put(safeUrl, bmp)
                imageView.setImageBitmap(bmp)
                imageView.visibility = View.VISIBLE
            } else {
                imageView.visibility = View.GONE
                onError?.invoke()
            }
        }
    }

    private suspend fun loadFromDiskOrNetwork(url: String): Bitmap? = withContext(Dispatchers.IO) {
        val dir = diskDir
        val file = dir?.let { File(it, sha256Short(url) + ".img") }
        if (file != null && file.isFile && file.length() in 1L..MAX_DOWNLOAD_BYTES.toLong()) {
            val decoded = decodeSampled(file.readBytes())
            if (decoded != null) {
                file.setLastModified(System.currentTimeMillis())
                return@withContext decoded
            } else {
                file.delete()
            }
        }
        val req = Request.Builder()
            .url(url)
            .get()
            .addHeader("Accept", "image/*")
            .build()
        val bytes = imageClient.awaitExecute(req).use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val body = resp.body ?: return@withContext null
            if (body.contentLength() > MAX_DOWNLOAD_BYTES) return@withContext null
            body.byteStream().use { stream ->
                val out = ByteArrayOutputStream()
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
        }
        val bmp = decodeSampled(bytes) ?: return@withContext null
        if (dir != null && file != null) {
            var tmp: File? = null
            try {
                if (!dir.exists()) dir.mkdirs()
                tmp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(bytes)
                    tmp.delete()
                }
                trimDiskCache(dir)
            } catch (_: Exception) {
                try { tmp?.delete() } catch (_: Exception) {}
            }
        }
        bmp
    }

    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > TARGET_MAX_WIDTH) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun trimDiskCache(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_DISK_BYTES * 3L / 4L) break
            total -= f.length()
            f.delete()
        }
    }

    private fun sha256Short(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it) }
    }
}
