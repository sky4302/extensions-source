package eu.kanade.tachiyomi.extension.all.lunaranime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.RectF
import android.util.Base64
import keiyoushi.source.model.Page
import keiyoushi.utils.parseAs
import keiyoushi.utils.sha256
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import java.io.File
import java.io.IOException

internal val DECOY_IMAGE_PATHS = listOf("/api/cdn/p/", "/api/manga/pg/", "/cdn/admin/manga/unknown/")
internal const val DECOY_IMAGE_MESSAGE = "Lunar Manga returned placeholder images. Open the chapter in WebView and try again."
internal const val VEIL_FRAGMENT_PREFIX = "veil="

// Draws the captured veil tiles over the banners burned into the page, as the site's reader does
class VeilInterceptor(
    private val cdnHost: String,
    private val veilCacheDir: File,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val chapterImage = request.tag(Page::class.java) != null
        if (request.url.encodedPath.isDecoyPath()) throw IOException(DECOY_IMAGE_MESSAGE)

        val veilKey = request.url.fragment
            ?.takeIf { it.startsWith(VEIL_FRAGMENT_PREFIX) }
            ?.removePrefix(VEIL_FRAGMENT_PREFIX)
            ?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }

        if (request.url.host != cdnHost && veilKey == null) {
            return chain.proceed(request).checkForDecoy(chapterImage)
        }

        val response = chain.proceedWithRetry(request, PAGE_RETRIES).checkForDecoy(chapterImage)
        val veilFile = veilKey?.let { File(veilCacheDir, it) }?.takeIf { it.isFile }
        if (veilFile == null || !response.isSuccessful) return response

        val veil = veilFile.inputStream().use { it.parseAs<LunarVeilCache>() }
        if (veil.tiles.isEmpty()) return response

        val page = response.use {
            BitmapFactory.decodeStream(it.body.byteStream(), null, BitmapFactory.Options().apply { inMutable = true })
        } ?: throw IOException("Failed to decode page")

        try {
            page.drawVeil(veil)
            val buffer = Buffer()
            page.compress(Bitmap.CompressFormat.JPEG, 90, buffer.outputStream())
            return response.newBuilder()
                .body(buffer.asResponseBody(JPEG_MEDIA_TYPE, buffer.size))
                .build()
        } finally {
            page.recycle()
        }
    }

    private fun Response.checkForDecoy(chapterImage: Boolean): Response {
        if (generateSequence(this) { it.priorResponse }.any { it.request.url.encodedPath.isDecoyPath() }) {
            close()
            throw IOException(DECOY_IMAGE_MESSAGE)
        }
        if (chapterImage && isSuccessful && (body.contentLength() == DECOY_BANNER_BYTES || (body.contentLength() < 0 && body.contentType()?.subtype == "png"))) {
            val preview = peekBody(DECOY_BANNER_BYTES + 1).bytes()
            if (preview.size.toLong() == DECOY_BANNER_BYTES && preview.sha256().toHexString() == DECOY_BANNER_SHA256) {
                close()
                throw IOException(DECOY_IMAGE_MESSAGE)
            }
        }
        return this
    }

    private fun String.isDecoyPath(): Boolean = DECOY_IMAGE_PATHS.any { startsWith(it) }

    private fun Bitmap.drawVeil(veil: LunarVeilCache) {
        val canvas = Canvas(this)
        for (tile in veil.tiles) {
            val bytes = Base64.decode(tile.data.substringAfter("base64,"), Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IOException("Failed to decode page veil")
            try {
                val left = tile.left * width
                val top = tile.top * height
                val right = (tile.left + tile.width) * width
                val bottom = (tile.top + tile.height) * height
                canvas.drawBitmap(bitmap, null, RectF(left, top, right, bottom), null)
            } finally {
                bitmap.recycle()
            }
        }
    }

    // The vault answers 503 while it prepares a file; signed URLs with expired tokens fall back to the unsigned path on 404
    private fun Interceptor.Chain.proceedWithRetry(request: Request, retries: Int): Response {
        var response = proceed(request)
        if (response.code == 404 && request.url.host == cdnHost) {
            stripSignedSuffix(request.url)?.let { fallbackUrl ->
                response.close()
                response = proceed(request.newBuilder().url(fallbackUrl).build())
            }
        }
        repeat(retries) { attempt ->
            if (response.code != 503 || call().isCanceled()) return response
            response.close()
            Thread.sleep(RETRY_STEP_MS * (attempt + 1))
            response = proceed(request)
        }
        return response
    }

    private fun stripSignedSuffix(url: HttpUrl): HttpUrl? {
        val segments = url.encodedPathSegments
        val last = segments.lastOrNull() ?: return null
        val match = SIGNED_SUFFIX_REGEX.matchEntire(last) ?: return null
        if (match.groupValues[2] == "70000000") return null
        val unsigned = match.groupValues[1] + match.groupValues[3]
        return url.newBuilder().setEncodedPathSegment(segments.lastIndex, unsigned).build()
    }

    companion object {
        private const val PAGE_RETRIES = 4
        private const val RETRY_STEP_MS = 600L
        private const val DECOY_BANNER_BYTES = 644131L
        private const val DECOY_BANNER_SHA256 = "df5d5a270e29760ea310eccd4c131bc73271c647d3780c0d09e3bc93fe864ac4"
        private val SIGNED_SUFFIX_REGEX = Regex("""^(.+)~(0|[1-9a-f][0-9a-f]{0,7})-[0-9a-f]{12}(\.[^.]+)$""")
        private val JPEG_MEDIA_TYPE = "image/jpeg".toMediaType()
    }
}
