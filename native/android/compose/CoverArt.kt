package com.moekoe.music.compose

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

/**
 * 封面图的内存缓存与下载。
 *
 * 构建是离线的、不允许新增图片库依赖，所以直接用 `HttpURLConnection + BitmapFactory`：
 * - 内存 `LruCache` 按字节数计（上限取堆的 1/8，夹在 8–48MB），同一封面切回切去不重复下载；
 * - 只在 `Dispatchers.IO` 调用（见 [loadArtwork]）；
 * - 只接受 http/https；限制响应体大小并二次采样到 ≤ 1024px，避免把超大图或异常响应读爆内存；
 * - 不打印封面 URL（含签名参数），失败只返回 null，由界面显示 `♫` 占位。
 */
private const val ARTWORK_MAX_DIMENSION = 1024
private const val ARTWORK_MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024

internal object ArtworkCache {
    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(budgetBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            // 交给 GC 回收；不主动 recycle，避免仍在绘制中的 Bitmap 被回收后抛 "Canvas: trying to use a recycled bitmap"。
        }
    }

    private fun budgetBytes(): Int {
        val heap = runCatching { Runtime.getRuntime().maxMemory() }.getOrDefault(128L * 1024 * 1024)
        return (heap / 8L).coerceIn(8L * 1024 * 1024, 48L * 1024 * 1024).toInt()
    }

    fun get(url: String): Bitmap? = runCatching { cache.get(url) }.getOrNull()

    fun put(url: String, bitmap: Bitmap) {
        runCatching { cache.put(url, bitmap) }
    }

    fun clear() {
        runCatching { cache.evictAll() }
    }
}

/** 在 IO 线程取封面：内存缓存 → 网络下载 → 写缓存。失败返回 null（界面走占位）。 */
internal suspend fun loadArtwork(url: String): Bitmap? = withContext(Dispatchers.IO) {
    if (url.isBlank()) return@withContext null
    ArtworkCache.get(url)?.let { return@withContext it }
    val bitmap = runCatching { downloadArtwork(url) }.getOrNull()
    if (bitmap != null) ArtworkCache.put(url, bitmap)
    bitmap
}

private fun downloadArtwork(url: String): Bitmap? {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return null
    if (parsed.protocol != "http" && parsed.protocol != "https") return null
    val connection = (runCatching { parsed.openConnection() }.getOrNull() as? HttpURLConnection) ?: return null
    try {
        connection.connectTimeout = 8_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = true
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", "MoeKoeMusic")
        connection.setRequestProperty("Accept", "image/*")
        connection.connect()
        val code = connection.responseCode
        if (code !in 200..299) return null
        val declared = connection.contentLengthLong
        if (declared > ARTWORK_MAX_DOWNLOAD_BYTES) return null
        val bytes = connection.inputStream.use { readBounded(it, ARTWORK_MAX_DOWNLOAD_BYTES) } ?: return null
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sourceMax = max(bounds.outWidth, bounds.outHeight)
        if (sourceMax <= 0) return null
        var sample = 1
        while (sourceMax / (sample * 2) >= ARTWORK_MAX_DIMENSION) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } finally {
        runCatching { connection.disconnect() }
    }
}

private fun readBounded(input: InputStream, limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * 当前封面 Bitmap：切歌（URL 变化）时先取内存缓存，没有就异步下载；失败/无封面返回 null。
 * 调用方据此画占位渐变 + `♫`。
 */
@Composable
internal fun rememberArtworkBitmap(url: String?, cacheKey: String? = null): Bitmap? {
    val key = url?.takeIf { it.isNotBlank() }
    var bitmap by remember(key) { mutableStateOf(key?.let { ArtworkCache.get(it) }) }
    LaunchedEffect(key, cacheKey) {
        if (key == null) {
            bitmap = null
            return@LaunchedEffect
        }
        ArtworkCache.get(key)?.let {
            bitmap = it
            return@LaunchedEffect
        }
        bitmap = null
        bitmap = loadArtwork(key)
    }
    return bitmap
}

/**
 * 旋转唱片：外圈留白 + 圆形封面；`rotation` 由页面顶层持有（封面⇄歌词翻页时不丢角度），
 * 只在 draw 阶段读取，不触发逐帧重组。暂停时 [rotation] 不再前进，唱片停在当前角度。
 */
@Composable
internal fun SpinningDisc(
    artworkUrl: String?,
    rotation: () -> Float,
    size: Dp,
    palette: PlayerPalette,
    cacheKey: String? = null,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberArtworkBitmap(artworkUrl, cacheKey)
    val innerSize = size * (1f - 26f / 300f)
    val ringColor = if (palette.dark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.75f)
    val placeholderFont = with(LocalDensity.current) { (innerSize * 0.42f).toSp() }

    Box(
        modifier = modifier
            .size(size)
            .shadow(elevation = 16.dp, shape = CircleShape, clip = false)
            .clip(CircleShape)
            .background(ringColor),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(innerSize)
                .clip(CircleShape)
                .graphicsLayer { rotationZ = rotation() },
            contentAlignment = Alignment.Center,
        ) {
            val image = remember(bitmap) { bitmap?.asImageBitmap() }
            if (image != null) {
                Image(
                    bitmap = image,
                    contentDescription = "专辑封面",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.linearGradient(listOf(palette.placeholderStart, palette.placeholderEnd))),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "♫",
                        style = TextStyle(
                            color = palette.textTertiary,
                            fontSize = placeholderFont,
                            fontWeight = FontWeight.Normal,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
