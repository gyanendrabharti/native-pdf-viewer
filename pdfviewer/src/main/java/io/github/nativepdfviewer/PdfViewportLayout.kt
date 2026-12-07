package io.github.nativepdfviewer

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.LruCache
import java.util.concurrent.Future
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class PdfViewportPosition(
    val pageIndex: Int,
    val pageFraction: Float,
    val horizontalFraction: Float,
    val zoom: Float,
)

internal class PdfViewportLayout private constructor(
    val pages: List<PdfLayoutPage>,
    val height: Float,
) {
    fun pageAt(y: Float): Int {
        val index = firstPageEndingAfter(y).coerceAtMost(pages.lastIndex)
        if (index > 0 && y < (pages[index - 1].bottom + pages[index].top) / 2f) {
            return index - 1
        }
        return index
    }

    fun visiblePages(top: Float, bottom: Float): IntRange {
        val start = firstPageEndingAfter(top)
        var end = start
        while (end < pages.size && pages[end].top < bottom) end++
        return start until end
    }

    private fun firstPageEndingAfter(y: Float): Int {
        var low = 0
        var high = pages.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (pages[middle].bottom <= y) low = middle + 1 else high = middle
        }
        return low
    }

    companion object {
        val Empty = PdfViewportLayout(emptyList(), 0f)

        fun create(sizes: List<PdfPageSize>, viewportWidth: Float, gap: Float): PdfViewportLayout {
            if (sizes.isEmpty() || viewportWidth <= 0f) return Empty

            val margin = min(gap, viewportWidth / 8f)
            val widestPage = sizes.maxOf(PdfPageSize::width)
            val scale = (viewportWidth - 2f * margin) / widestPage
            var top = gap
            val pages = sizes.mapIndexed { index, size ->
                val left = (viewportWidth - size.width * scale) / 2f
                PdfLayoutPage(index, size, left, top, scale).also { top = it.bottom + gap }
            }
            return PdfViewportLayout(pages, top)
        }
    }
}

internal data class PdfLayoutPage(
    val index: Int,
    val size: PdfPageSize,
    val left: Float,
    val top: Float,
    val pixelsPerPoint: Float,
) {
    val width: Float = size.width * pixelsPerPoint
    val height: Float = size.height * pixelsPerPoint
    val bottom: Float = top + height

    val preview: PdfRenderTile by lazy(LazyThreadSafetyMode.NONE) {
        val scale = min(pixelsPerPoint, PREVIEW_EDGE_PX / max(size.width, size.height))
        PdfRenderTile(
            index, scale, 0, 0, ceil(size.width * scale).toInt(), ceil(size.height * scale).toInt(),
            isPreview = true,
        )
    }

    fun visibleTiles(
        pageRect: RectF,
        viewport: RectF,
        zoom: Float,
        detailZoom: Float,
    ): List<PdfRenderTile> {
        val scale = pixelsPerPoint * detailZoom
        if (scale <= preview.pixelsPerPoint * 1.04f || !RectF.intersects(pageRect, viewport)) {
            return emptyList()
        }

        val widthPx = ceil(size.width * scale).toInt()
        val heightPx = ceil(size.height * scale).toInt()
        val toRaster = detailZoom / zoom
        val firstColumn = floor(max(0f, viewport.left - pageRect.left) * toRaster / TILE_EDGE_PX).toInt()
        val firstRow = floor(max(0f, viewport.top - pageRect.top) * toRaster / TILE_EDGE_PX).toInt()
        val columnLimit = ceil(min(widthPx.toFloat(), (viewport.right - pageRect.left) * toRaster) / TILE_EDGE_PX)
            .toInt()
        val rowLimit = ceil(min(heightPx.toFloat(), (viewport.bottom - pageRect.top) * toRaster) / TILE_EDGE_PX)
            .toInt()

        return buildList {
            for (row in firstRow until rowLimit) {
                for (column in firstColumn until columnLimit) {
                    val left = column * TILE_EDGE_PX
                    val top = row * TILE_EDGE_PX
                    add(
                        PdfRenderTile(
                            index, scale, left, top,
                            min(TILE_EDGE_PX, widthPx - left), min(TILE_EDGE_PX, heightPx - top),
                        ),
                    )
                }
            }
        }
    }

    private companion object {
        const val PREVIEW_EDGE_PX = 768f
        const val TILE_EDGE_PX = 384
    }
}

internal data class PdfRenderTile(
    val pageIndex: Int,
    val pixelsPerPoint: Float,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val isPreview: Boolean = false,
)

/** Keeps page previews available while replacing the detail tiles for a new zoom level. */
internal class PdfViewportTiles {
    private val cacheBytes = (Runtime.getRuntime().maxMemory() / 8L)
        .coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES).toInt()
    private val previews = bitmapCache(cacheBytes / 3)
    private val details = bitmapCache(cacheBytes - cacheBytes / 3)
    private val pending = mutableMapOf<PdfRenderTile, RenderRequest>()
    private val failed = linkedSetOf<PdfRenderTile>()
    private var lastDetailZoom = 1f

    fun detailLevel(zoom: Float, width: Float, height: Float, pinching: Boolean): Float {
        if (pinching) return lastDetailZoom

        // Reserve room for tiles that only partly intersect the viewport.
        val maxScale = sqrt((details.maxSize() / 8f) / (width * height)).coerceAtMost(1f)
        lastDetailZoom = (floor(zoom * maxScale * 8f).coerceAtLeast(1f)) / 8f
        return lastDetailZoom
    }

    fun get(tile: PdfRenderTile): Bitmap? = cacheFor(tile).get(tile)

    fun hasFailed(tile: PdfRenderTile): Boolean = tile in failed

    fun request(
        backend: PdfRendererBackend,
        tiles: List<PdfRenderTile>,
        invalidate: () -> Unit,
    ) {
        val wanted = tiles.toSet()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in wanted) {
                entry.value.future?.cancel(false)
                iterator.remove()
            }
        }

        for (tile in tiles) {
            if (pending.size >= MAX_PENDING) break
            if (tile in pending || tile in failed || get(tile) != null) continue

            val request = RenderRequest()
            pending[tile] = request
            request.future = backend.render(
                tile.pageIndex, tile.pixelsPerPoint, tile.left, tile.top, tile.width, tile.height,
            ) { result ->
                if (pending[tile] !== request) {
                    result.getOrNull()?.recycle()
                    return@render
                }

                pending.remove(tile)
                result.fold(
                    onSuccess = { cacheFor(tile).put(tile, it) },
                    onFailure = {
                        failed.add(tile)
                        if (failed.size > MAX_FAILED) failed.remove(failed.first())
                    },
                )
                invalidate()
            }
        }
    }

    fun clear() {
        pending.values.forEach { it.future?.cancel(false) }
        pending.clear()
        previews.evictAll()
        details.evictAll()
        failed.clear()
        lastDetailZoom = 1f
    }

    private fun cacheFor(tile: PdfRenderTile) = if (tile.isPreview) previews else details

    private fun bitmapCache(bytes: Int) = object : LruCache<PdfRenderTile, Bitmap>(bytes) {
        // Canvas may still hold the last frame's bitmap after eviction.
        override fun sizeOf(key: PdfRenderTile, value: Bitmap): Int = value.allocationByteCount
    }

    private class RenderRequest {
        var future: Future<*>? = null
    }

    private companion object {
        const val MIN_CACHE_BYTES = 9L * 1024 * 1024
        const val MAX_CACHE_BYTES = 32L * 1024 * 1024
        const val MAX_PENDING = 4
        const val MAX_FAILED = 96
    }
}
