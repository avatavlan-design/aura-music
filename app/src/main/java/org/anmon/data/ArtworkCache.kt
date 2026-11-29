package org.anmon.data

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.anmon.model.Track

/**
 * Memory-bounded, album-keyed, downsampled artwork cache for embedded audio cover art.
 *
 * Key RAM and performance design choices:
 * - **Byte-bounded LRU**: Tracks actual decoded bitmap memory in KB (`allocationByteCount / 1024`),
 *   capped at `min(maxHeap / 8, 24 MB)` so high-resolution FLAC/MP3 embedded covers cannot cause
 *   out-of-memory spikes.
 * - **Two size buckets ([SizeBucket.THUMB] 160px, [SizeBucket.LARGE] 600px)**: Avoids decoding
 *   multi-megapixel images into full 36 MB `ARGB_8888` bitmaps when rendering 48dp list rows.
 * - **Album-level deduplication**: Tracks belonging to the same album share a single decoded
 *   bitmap entry in RAM instead of duplicating identical cover art per track.
 * - **Off-main-thread decoding**: All `MediaMetadataRetriever` and `BitmapFactory` work executes
 *   strictly on [Dispatchers.IO].
 */
object ArtworkCache {

    /** Target display resolution tiers for decoded album artwork. */
    enum class SizeBucket(val maxDimensionPx: Int) {
        /** Compact thumbnail for song rows, album grids, mini-player, and widgets. */
        THUMB(160),
        /** High-clarity artwork for the fullscreen Now Playing sheet and notifications. */
        LARGE(600)
    }

    // === Cache Storage ===

    private val maxCacheKb: Int = run {
        val eighthHeapKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt()
        eighthHeapKb.coerceIn(4 * 1024, 24 * 1024)
    }

    private val bitmapCache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    /** Thread-safe bounded LRU of album/track keys known to have no embedded artwork, avoiding repeated IO. */
    private val negativeCache = LruCache<String, Boolean>(512)

    // === Public Lookup API ===

    /**
     * Returns an already-cached decoded [Bitmap] synchronously without performing disk/IPC work,
     * or `null` if the entry is not yet resident in RAM.
     */
    fun getCachedBitmap(track: Track, bucket: SizeBucket = SizeBucket.THUMB): Bitmap? {
        return bitmapCache.get(buildCacheKey(track, bucket))?.takeIf { !it.isRecycled }
    }

    /**
     * Loads and caches a downsampled [Bitmap] for [track] sized for [bucket].
     * Returns `null` when the track has no embedded cover art or cannot be decoded.
     */
    suspend fun getArtworkBitmap(
        context: Context,
        track: Track,
        bucket: SizeBucket = SizeBucket.THUMB
    ): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val albumKey = buildAlbumArtKey(track)
            val cacheKey = "${bucket.name}_$albumKey"

            // 1. Check decoded Bitmap LRU cache
            bitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }
            if (negativeCache.get(albumKey) != null) return@withContext null

            // 2. Early exit for formats that never contain embedded cover art
            if (!track.hasEmbeddedArtwork ||
                track.id.startsWith("sample_") ||
                track.uri.endsWith(".wav", ignoreCase = true) ||
                track.mimeType.contains("wav", ignoreCase = true) ||
                track.uri.endsWith(".mid", ignoreCase = true)
            ) {
                negativeCache.put(albumKey, true)
                return@withContext null
            }

            val targetPx = bucket.maxDimensionPx

            // 3. MediaStore fast path (downsampled directly by ContentResolver on Android Q+)
            if (track.albumId != null && track.albumId > 0L) {
                val mediaStoreBitmap = loadFromMediaStore(context, track, targetPx)
                if (mediaStoreBitmap != null && !mediaStoreBitmap.isRecycled) {
                    bitmapCache.put(cacheKey, mediaStoreBitmap)
                    return@withContext mediaStoreBitmap
                }
            }

            // 4. Embedded APIC/Vorbis picture extraction for file/SAF audio formats
            val ext = track.uri.substringAfterLast('.', "").lowercase()
            val isSupportedFormat = ext in SUPPORTED_ART_EXTENSIONS ||
                track.mimeType.contains("mpeg", ignoreCase = true) ||
                track.mimeType.contains("flac", ignoreCase = true) ||
                track.mimeType.contains("mp4", ignoreCase = true) ||
                track.mimeType.contains("ogg", ignoreCase = true)

            if (!isSupportedFormat) {
                negativeCache.put(albumKey, true)
                return@withContext null
            }

            val decoded = extractDownsampledEmbeddedBitmap(context, track, targetPx)
            if (decoded != null && !decoded.isRecycled) {
                bitmapCache.put(cacheKey, decoded)
                decoded
            } else {
                negativeCache.put(albumKey, true)
                null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /** Clears all cached bitmaps and negative-lookup entries (useful for testing or low-memory hooks). */
    fun clear() {
        bitmapCache.evictAll()
        negativeCache.evictAll()
    }

    // === Internal Keying & Downsampling Helpers ===

    internal fun buildAlbumArtKey(track: Track): String {
        val albumId = track.albumId
        if (albumId != null && albumId > 0L) {
            return "albumId_$albumId"
        }
        val normalizedAlbum = track.album.trim().lowercase()
        if (normalizedAlbum.isNotEmpty() && normalizedAlbum != "unknown album") {
            val normalizedArtist = track.artist.trim().lowercase()
            return "album_${normalizedAlbum}|${normalizedArtist}|${track.folderPath.lowercase()}"
        }
        return "track_${track.id}"
    }

    private fun buildCacheKey(track: Track, bucket: SizeBucket): String {
        return "${bucket.name}_${buildAlbumArtKey(track)}"
    }

    private fun loadFromMediaStore(context: Context, track: Track, targetPx: Int): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentUri = Uri.parse(track.uri)
                val thumb = context.contentResolver.loadThumbnail(contentUri, Size(targetPx, targetPx), null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && thumb.config == Bitmap.Config.HARDWARE) {
                    val soft = thumb.copy(Bitmap.Config.RGB_565, false)
                    if (soft != null) {
                        thumb.recycle()
                        soft
                    } else {
                        thumb
                    }
                } else {
                    thumb
                }
            } else {
                val albumArtUri = ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"),
                    track.albumId ?: return null
                )
                context.contentResolver.openInputStream(albumArtUri)?.use { input ->
                    val bytes = input.readBytes()
                    if (bytes.isNotEmpty()) decodeDownsampledBytes(bytes, targetPx) else null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractDownsampledEmbeddedBitmap(
        context: Context,
        track: Track,
        targetPx: Int
    ): Bitmap? {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever()
            if (track.uri.startsWith("file://") || track.uri.startsWith("/")) {
                val path = if (track.uri.startsWith("file://")) Uri.parse(track.uri).path ?: track.uri else track.uri
                retriever.setDataSource(path)
            } else {
                retriever.setDataSource(context, Uri.parse(track.uri))
            }
            val rawBytes = retriever.embeddedPicture
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                decodeDownsampledBytes(rawBytes, targetPx)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever?.release()
            } catch (_: Throwable) {}
        }
    }

    /**
     * Two-pass `BitmapFactory` decode that reads image bounds first and computes a power-of-two
     * `inSampleSize` so large embedded JPEGs/PNGs never allocate full-resolution bitmaps in RAM.
     */
    internal fun decodeDownsampledBytes(bytes: ByteArray, maxDimensionPx: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)

            val srcWidth = boundsOpts.outWidth
            val srcHeight = boundsOpts.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) return null

            val sampleSize = calculateInSampleSize(srcWidth, srcHeight, maxDimensionPx)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun calculateInSampleSize(srcWidth: Int, srcHeight: Int, reqSizePx: Int): Int {
        var inSampleSize = 1
        val maxSrc = maxOf(srcWidth, srcHeight)
        if (maxSrc > reqSizePx) {
            val halfMax = maxSrc / 2
            while (halfMax / inSampleSize >= reqSizePx) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private val SUPPORTED_ART_EXTENSIONS = setOf("mp3", "flac", "m4a", "mp4", "ogg", "opus")
}
