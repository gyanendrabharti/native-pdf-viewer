package io.github.nativepdfviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

sealed interface PdfLoadState {
    data object Idle : PdfLoadState
    data object Loading : PdfLoadState
    data class Ready(val pageCount: Int) : PdfLoadState
    data class Error(val error: Throwable) : PdfLoadState
}

/** A continuous PDF viewer. Call its public methods and set listeners on the main thread. */
class NativePdfView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var showPageNumber: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var onLoadStateChanged: ((PdfLoadState) -> Unit)? = null
    var onPageChanged: ((pageNumber: Int, pageCount: Int) -> Unit)? = null

    var loadState: PdfLoadState = PdfLoadState.Idle
        private set

    val pageCount: Int get() = pageSizes.size

    /** One-based page number, or zero before a document has loaded. */
    var currentPage: Int = 0
        private set

    private val density = resources.displayMetrics.density
    private val viewport = RectF()
    private val pageRect = RectF()
    private val bitmapRect = RectF()
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val counterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD263238.toInt()
    }

    private val counterTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
    }

    private val errorTextPaint = Paint(counterTextPaint).apply { color = 0xFF455A64.toInt() }
    private val scroller = OverScroller(context)
    private val tiles = PdfViewportTiles()
    private var backend: PdfRendererBackend? = null
    private var documentUri: Uri? = null
    private var pageSizes = emptyList<PdfPageSize>()
    private var layout = PdfViewportLayout.Empty
    private var savedPosition: PdfViewportPosition? = null
    private var pendingPage: Int? = null
    private var lastReportedPage = 0
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var pinchFocusX = 0f
    private var pinchFocusY = 0f
    private var pinching = false
    private var hadMultiplePointers = false

    private val maxX: Float
        get() = (viewport.width() * (zoom - 1f)).coerceAtLeast(0f)

    private val maxY: Float
        get() = (layout.height * zoom - viewport.height()).coerceAtLeast(0f)

    private val pinchDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scroller.forceFinished(true)
                pinching = true
                pinchFocusX = detector.focusX - viewport.left
                pinchFocusY = detector.focusY - viewport.top
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (!factor.isFinite()) return false
                val focusX = detector.focusX - viewport.left
                val focusY = detector.focusY - viewport.top
                val newZoom = (zoom * factor).coerceIn(1f, MAX_ZOOM)
                val ratio = newZoom / zoom
                val x = (offsetX + pinchFocusX) * ratio - focusX
                val y = (offsetY + pinchFocusY) * ratio - focusY
                zoom = newZoom
                pinchFocusX = focusX
                pinchFocusY = focusY
                moveTo(x, y)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                pinching = false
                postInvalidateOnAnimation()
            }
        },
    ).apply {
        isQuickScaleEnabled = false
        isStylusScaleEnabled = false
    }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (!pinching && e2.pointerCount == 1) {
                    moveTo(offsetX + distanceX, offsetY + distanceY)
                }
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (hadMultiplePointers) return false
                scroller.fling(
                    offsetX.toInt(), offsetY.toInt(), -velocityX.toInt(), -velocityY.toInt(),
                    0, maxX.toInt(), 0, maxY.toInt(),
                )
                postInvalidateOnAnimation()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean = performClick()
        },
    ).apply { setIsLongpressEnabled(false) }

    init {
        if (background == null) setBackgroundColor(0xFFE8EBEF.toInt())
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
        setScrollContainer(true)
    }

    /** Open a document URI the app can read. Repeating a URI reloads that document. */
    fun load(uri: Uri) {
        requireMainThread()
        resetDocument()
        documentUri = uri
        savedPosition = null
        pendingPage = null
        publishState(PdfLoadState.Loading)
        startIfAttached()
    }

    /** Release the current document and reset the viewport. */
    fun clear() {
        requireMainThread()
        documentUri = null
        savedPosition = null
        pendingPage = null
        resetDocument()
        publishState(PdfLoadState.Idle)
    }

    /** Jump to a one-based page. Calls made while loading are applied when the layout is ready. */
    fun scrollToPage(pageNumber: Int) {
        requireMainThread()
        require(pageNumber >= 1 && (pageCount == 0 || pageNumber <= pageCount)) {
            "Page number is out of range: $pageNumber"
        }
        pendingPage = pageNumber
        applyPendingPage()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startIfAttached()
    }

    override fun onDetachedFromWindow() {
        capturePosition()?.let { savedPosition = it }
        resetDocument()
        loadState = if (documentUri == null) PdfLoadState.Idle else PdfLoadState.Loading
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val newRight = (width - paddingRight).coerceAtLeast(paddingLeft)
        val newBottom = (height - paddingBottom).coerceAtLeast(paddingTop)
        if (viewport.left == paddingLeft.toFloat() && viewport.top == paddingTop.toFloat() &&
            viewport.right == newRight.toFloat() && viewport.bottom == newBottom.toFloat()
        ) return

        capturePosition()?.let { savedPosition = it }
        viewport.set(paddingLeft.toFloat(), paddingTop.toFloat(), newRight.toFloat(), newBottom.toFloat())
        rebuildLayout()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (layout.pages.isEmpty() || viewport.isEmpty) return

        val pageRange = layout.visiblePages(offsetY / zoom, (offsetY + viewport.height()) / zoom)
        val previews = mutableListOf<PdfRenderTile>()
        val details = mutableListOf<PdfRenderTile>()
        val detailLevel = tiles.detailLevel(zoom, viewport.width(), viewport.height(), pinching)
        val save = canvas.save()
        canvas.clipRect(viewport)

        for (index in pageRange) {
            val page = layout.pages[index]
            setPageRect(page)
            canvas.drawRect(pageRect, pagePaint)
            val pageSave = canvas.save()
            canvas.clipRect(pageRect)

            val preview = page.preview
            previews.add(preview)
            if (!drawTile(canvas, page, preview) && tiles.hasFailed(preview)) {
                canvas.drawText(
                    context.getString(R.string.native_pdf_viewer_page_unavailable),
                    pageRect.centerX(), max(pageRect.top, viewport.top) + dp(28f), errorTextPaint,
                )
            }
            for (tile in page.visibleTiles(pageRect, viewport, zoom, detailLevel)) {
                if (!drawTile(canvas, page, tile) && !pinching) details.add(tile)
            }
            canvas.restoreToCount(pageSave)
        }
        canvas.restoreToCount(save)

        val prefetch = listOfNotNull(
            layout.pages.getOrNull(pageRange.last + 1)?.preview,
            layout.pages.getOrNull(pageRange.first - 1)?.preview,
        )
        backend?.let { tiles.request(it, previews + details + prefetch, ::postInvalidateOnAnimation) }
        if (showPageNumber && currentPage > 0) drawPageCounter(canvas)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (layout.pages.isEmpty()) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hadMultiplePointers = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> hadMultiplePointers = true
        }
        pinchDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)

        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) moveTo(scroller.currX.toFloat(), scroller.currY.toFloat())
    }

    override fun canScrollHorizontally(direction: Int): Boolean =
        canScroll(offsetX, maxX, direction)

    override fun canScrollVertically(direction: Int): Boolean =
        canScroll(offsetY, maxY, direction)

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.className = "android.widget.ScrollView"
        event.isScrollable = maxY > 0f
        if (currentPage > 0) {
            event.itemCount = pageCount
            event.fromIndex = currentPage - 1
            event.toIndex = currentPage - 1
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.ScrollView"
        if (currentPage > 0) {
            info.text = context.getString(
                R.string.native_pdf_viewer_page_description, currentPage, pageCount,
            )
        }
        val backwards = canScrollVertically(-1)
        val forwards = canScrollVertically(1)
        info.isScrollable = backwards || forwards
        if (backwards) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (forwards) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val direction = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!canScrollVertically(direction)) return false
        scroller.forceFinished(true)
        moveTo(offsetX, offsetY + viewport.height() * 0.8f * direction)
        return true
    }

    private fun startIfAttached() {
        val uri = documentUri ?: return
        if (!isAttachedToWindow || backend != null) return

        val session = PdfRendererBackend(context)
        backend = session
        if (loadState != PdfLoadState.Loading) publishState(PdfLoadState.Loading)
        if (backend !== session) return
        session.open(uri) { result ->
            if (backend !== session) return@open
            result.fold(
                onSuccess = { pages ->
                    pageSizes = pages
                    rebuildLayout()
                    publishState(PdfLoadState.Ready(pageCount))
                    reportPageChange()
                },
                onFailure = { error ->
                    resetDocument()
                    publishState(PdfLoadState.Error(error))
                },
            )
        }
    }

    private fun resetDocument() {
        scroller.forceFinished(true)
        pinching = false
        tiles.clear()
        val session = backend
        backend = null
        session?.close()
        pageSizes = emptyList()
        layout = PdfViewportLayout.Empty
        currentPage = 0
        lastReportedPage = 0
        offsetX = 0f
        offsetY = 0f
        zoom = 1f
        invalidate()
    }

    private fun rebuildLayout() {
        scroller.forceFinished(true)
        tiles.clear()
        layout = if (viewport.isEmpty) PdfViewportLayout.Empty else {
            PdfViewportLayout.create(pageSizes, viewport.width(), dp(12f))
        }
        if (layout.pages.isEmpty()) {
            invalidate()
            return
        }

        val position = savedPosition
        savedPosition = null
        if (position != null) {
            zoom = position.zoom
            val page = layout.pages[position.pageIndex.coerceIn(layout.pages.indices)]
            offsetX = position.horizontalFraction * maxX
            offsetY = (page.top + position.pageFraction * page.height) * zoom
        }
        if (!applyPendingPage()) moveTo(offsetX, offsetY)
    }

    private fun capturePosition(): PdfViewportPosition? {
        if (layout.pages.isEmpty()) return null

        val top = offsetY / zoom
        val pageIndex = layout.pageAt(top)
        val page = layout.pages[pageIndex]
        return PdfViewportPosition(
            pageIndex = pageIndex,
            pageFraction = (top - page.top) / page.height,
            horizontalFraction = if (maxX > 0f) offsetX / maxX else 0f,
            zoom = zoom,
        )
    }

    private fun applyPendingPage(): Boolean {
        val pageNumber = pendingPage ?: return false
        if (layout.pages.isEmpty()) return false

        val index = (pageNumber - 1).coerceIn(layout.pages.indices)
        val page = layout.pages[index]
        pendingPage = null
        scroller.forceFinished(true)
        moveTo(offsetX, (page.top + page.height / 2f) * zoom - viewport.height() / 2f, index + 1)
        return true
    }

    private fun moveTo(x: Float, y: Float, selectedPage: Int? = null) {
        offsetX = x.coerceIn(0f, maxX)
        offsetY = y.coerceIn(0f, maxY)
        currentPage = when {
            layout.pages.isEmpty() -> 0
            selectedPage != null -> selectedPage
            maxY < 0.5f || offsetY < 0.5f -> 1
            abs(offsetY - maxY) < 0.5f -> layout.pages.size
            else -> layout.pageAt((offsetY + viewport.height() / 2f) / zoom) + 1
        }
        postInvalidateOnAnimation()
        reportPageChange()
    }

    private fun reportPageChange() {
        if (loadState is PdfLoadState.Ready && currentPage > 0 && lastReportedPage != currentPage) {
            lastReportedPage = currentPage
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
            onPageChanged?.invoke(currentPage, pageCount)
        }
    }

    private fun publishState(state: PdfLoadState) {
        loadState = state
        onLoadStateChanged?.invoke(state)
    }

    private fun setPageRect(page: PdfLayoutPage) {
        val left = viewport.left + page.left * zoom - offsetX
        val top = viewport.top + page.top * zoom - offsetY
        pageRect.set(left, top, left + page.width * zoom, top + page.height * zoom)
    }

    private fun drawTile(canvas: Canvas, page: PdfLayoutPage, tile: PdfRenderTile): Boolean {
        val bitmap: Bitmap = tiles.get(tile) ?: return false
        val scale = page.pixelsPerPoint * zoom / tile.pixelsPerPoint
        val left = pageRect.left + tile.left * scale
        val top = pageRect.top + tile.top * scale
        bitmapRect.set(left, top, left + tile.width * scale, top + tile.height * scale)
        canvas.drawBitmap(bitmap, null, bitmapRect, bitmapPaint)
        return true
    }

    private fun drawPageCounter(canvas: Canvas) {
        val label = "$currentPage / $pageCount"
        val inset = dp(12f)
        val width = min(viewport.width(), counterTextPaint.measureText(label) + 2f * inset)
        val height = min(viewport.height(), counterTextPaint.textSize + dp(12f))
        val right = max(viewport.left + width, viewport.right - inset)
        val bottom = max(viewport.top + height, viewport.bottom - inset)
        val left = right - width
        val top = bottom - height
        canvas.drawRoundRect(left, top, right, bottom, height / 2f, height / 2f, counterPaint)
        val baseline = (top + bottom - counterTextPaint.ascent() - counterTextPaint.descent()) / 2f
        canvas.drawText(label, (left + right) / 2f, baseline, counterTextPaint)
    }

    private fun dp(value: Float): Float = value * density

    private fun canScroll(offset: Float, maxOffset: Float, direction: Int): Boolean =
        if (direction < 0) offset > 0.5f else offset < maxOffset - 0.5f

    private fun requireMainThread() {
        check(Looper.myLooper() === Looper.getMainLooper()) { "NativePdfView must be used on the main thread" }
    }

    private companion object {
        const val MAX_ZOOM = 5f
    }
}
