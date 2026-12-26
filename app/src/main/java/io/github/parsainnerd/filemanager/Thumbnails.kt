package io.github.parsainnerd.filemanager

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

private enum class Kind(val icon: String, val extensions: Set<String>) {
    IMAGE("🖼️", setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")),
    VIDEO("🎬", setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")),
    AUDIO("🎵", setOf("mp3", "m4a", "flac", "ogg", "wav", "aac", "opus", "amr")),
    APK("📄", setOf("apk")),
}

private val cache = object : LruCache<String, Bitmap>(
    (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}

/** Files known to have no picture, so they are not decoded again and again. */
private val missing = LruCache<String, Boolean>(2000)

@OptIn(ExperimentalCoroutinesApi::class)
private val loader = Dispatchers.IO.limitedParallelism(4)

/** Empties both levels. Blocking. Only the app's own cache is deleted. */
fun clearThumbnails(context: Context) {
    ThumbnailDisk.clear(context)
    cache.evictAll()
    missing.evictAll()
}

/** The picture of an image, video, song or APK, or an icon for everything else. */
@Composable
fun Thumbnail(
    path: String,
    name: String,
    isDir: Boolean,
    version: String,
    pixels: Int,
    iconSize: TextUnit,
    modifier: Modifier,
) {
    val kind = remember(name, isDir) {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (isDir) null else Kind.values().firstOrNull { extension in it.extensions }
    }
    val key = "$path|$version|$pixels"
    val context = LocalContext.current.applicationContext
    var bitmap by remember(key) { mutableStateOf(cache.get(key)) }
    LaunchedEffect(key) {
        if (bitmap == null && kind != null && missing.get(key) == null) {
            bitmap = withContext(loader) {
                // A broken or huge file must not take the app down.
                val loaded = try {
                    ThumbnailDisk.get(context, path, pixels)
                        ?: load(context, path, kind, pixels)?.let { shrink(it, pixels) }
                            ?.also { ThumbnailDisk.put(context, path, pixels, it) }
                } catch (e: Exception) {
                    null
                } catch (e: OutOfMemoryError) {
                    null
                }
                if (loaded == null) missing.put(key, true) else cache.put(key, loaded)
                loaded
            }
        }
    }
    Box(modifier.clip(RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
        val picture = bitmap
        if (picture != null) {
            Image(
                picture.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text(if (isDir) "📁" else kind?.icon ?: "📄", fontSize = iconSize)
        }
    }
}

private fun load(context: Context, path: String, kind: Kind, pixels: Int): Bitmap? {
    if (kind == Kind.APK) return apkIcon(context, path, pixels)
    if (kind == Kind.AUDIO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val cover = retriever.embeddedPicture ?: return null
            return decodeSmall(pixels) { BitmapFactory.decodeByteArray(cover, 0, cover.size, it) }
        } finally {
            retriever.release()
        }
    }
    if (Build.VERSION.SDK_INT >= 29) {
        // MediaStore keeps thumbnails on disk. Hidden and new files are not
        // indexed, so those are decoded from the file.
        runCatching { indexedThumbnail(context, path, kind, pixels) }.getOrNull()
            ?.let { return it }
        val size = Size(pixels, pixels)
        return if (kind == Kind.IMAGE) {
            ThumbnailUtils.createImageThumbnail(File(path), size, null)
        } else {
            ThumbnailUtils.createVideoThumbnail(File(path), size, null)
        }
    }
    return if (kind == Kind.IMAGE) {
        decodeSmall(pixels) { BitmapFactory.decodeFile(path, it) }
    } else {
        @Suppress("DEPRECATION")
        ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
    }
}

/** The icon of the app inside an APK, or null if it has none or is damaged. */
private fun apkIcon(context: Context, path: String, pixels: Int): Bitmap? {
    val manager = context.packageManager
    @Suppress("DEPRECATION")
    val app = manager.getPackageArchiveInfo(path, 0)?.applicationInfo ?: return null
    if (app.icon == 0) return null
    // Without these the icon is looked up outside the file.
    app.sourceDir = path
    app.publicSourceDir = path
    val drawable = app.loadIcon(manager)
    val bitmap = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
    drawable.setBounds(0, 0, pixels, pixels)
    drawable.draw(Canvas(bitmap))
    return bitmap
}

@RequiresApi(29)
private fun indexedThumbnail(context: Context, path: String, kind: Kind, pixels: Int): Bitmap? {
    val id = context.contentResolver.query(
        MediaStore.Files.getContentUri("external"),
        arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.DATA} = ?",
        arrayOf(path),
        null,
    )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
    val collection =
        if (kind == Kind.IMAGE) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    return context.contentResolver.loadThumbnail(
        ContentUris.withAppendedId(collection, id),
        Size(pixels, pixels),
        null,
    )
}

/** Reads the dimensions first, then decodes at a fraction of the full size. */
private fun decodeSmall(pixels: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
    val options = BitmapFactory.Options()
    options.inJustDecodeBounds = true
    decode(options)
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) / (sample * 2) >= pixels) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    return decode(options)
}

private fun shrink(bitmap: Bitmap, pixels: Int): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= pixels * 2) return bitmap
    val scale = pixels * 2f / longest
    return Bitmap.createScaledBitmap(
        bitmap,
        (bitmap.width * scale).toInt().coerceAtLeast(1),
        (bitmap.height * scale).toInt().coerceAtLeast(1),
        true,
    )
}
