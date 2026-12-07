package io.github.nativepdfviewer

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class PdfPageSize(val width: Int, val height: Int)

/** Owns one document. Call from the main thread and receive results there. */
internal class PdfRendererBackend(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val cacheDir = context.applicationContext.cacheDir
    private val mainThread = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
    ) { task -> Thread(task, "NativePdfRenderer") }
    private val opening = CancellationSignal()
    private val closed = AtomicBoolean()
    private val stagingInput = AtomicReference<InputStream?>()

    private var openStarted = false

    // Only the worker touches the renderer and its staged file.
    private var renderer: PdfRenderer? = null
    private var stagedFile: File? = null

    fun open(uri: Uri, onResult: (Result<List<PdfPageSize>>) -> Unit) {
        check(!openStarted && !closed.get())
        openStarted = true
        worker.execute {
            if (closed.get()) return@execute
            val result = pdfResult { openDocument(uri) }
            if (result.isFailure) runCatching { releaseDocument() }
            mainThread.post {
                if (!closed.get()) onResult(result)
            }
        }
    }

    fun render(
        pageIndex: Int,
        pixelsPerPoint: Float,
        leftPx: Int,
        topPx: Int,
        widthPx: Int,
        heightPx: Int,
        onResult: (Result<Bitmap>) -> Unit,
    ): Future<*> {
        check(openStarted && !closed.get())
        val task = object : FutureTask<Unit>(Callable { Unit }) {
            override fun run() {
                if (closed.get()) cancel(false)
                if (isCancelled) return
                val result = pdfResult {
                    renderBitmap(pageIndex, pixelsPerPoint, leftPx, topPx, widthPx, heightPx)
                }
                // Keep cancellation available until the main thread receives the result.
                val posted = mainThread.post {
                    set(Unit)
                    if (closed.get() || isCancelled) {
                        result.getOrNull()?.recycle()
                    } else {
                        onResult(result)
                    }
                }
                if (!posted) {
                    cancel(false)
                    result.getOrNull()?.recycle()
                }
            }

            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                // PdfRenderer has no in-flight render cancellation. Drop the result if it finishes.
                val cancelled = super.cancel(false)
                if (cancelled) worker.remove(this)
                return cancelled
            }
        }
        worker.execute(task)
        return task
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return

        // A document provider may still be streaming a non-seekable PDF.
        runCatching { opening.cancel() }
        runCatching { stagingInput.getAndSet(null)?.close() }
        worker.queue.forEach { (it as? Future<*>)?.cancel(false) }
        worker.execute { runCatching { releaseDocument() } }
        worker.shutdown()
    }

    private fun openDocument(uri: Uri): List<PdfPageSize> {
        opening.throwIfCanceled()
        val descriptor = seekableDescriptor(uri)
        val document = try {
            PdfRenderer(descriptor)
        } catch (error: Throwable) {
            runCatching { descriptor.close() }
            throw error
        }
        renderer = document

        check(document.pageCount > 0) { "The PDF has no pages" }
        return List(document.pageCount) { index ->
            opening.throwIfCanceled()
            document.openPage(index).use { page ->
                check(page.width > 0 && page.height > 0) { "Invalid PDF page size" }
                PdfPageSize(page.width, page.height)
            }
        }
    }

    private fun seekableDescriptor(uri: Uri): ParcelFileDescriptor {
        val asset = resolver.openAssetFileDescriptor(uri, "r", opening)
            ?: throw FileNotFoundException("The PDF could not be opened")
        if (asset.startOffset != 0L || asset.declaredLength >= 0L) return stagePdf(asset)

        val descriptor = asset.parcelFileDescriptor
        try {
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            return descriptor
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.ESPIPE) {
                runCatching { asset.close() }
                throw error
            }
        } catch (error: Exception) {
            runCatching { asset.close() }
            throw error
        }

        return stagePdf(asset)
    }

    private fun stagePdf(asset: AssetFileDescriptor): ParcelFileDescriptor {
        val input = try {
            asset.createInputStream()
        } catch (error: Throwable) {
            runCatching { asset.close() }
            throw error
        }
        stagingInput.set(input)
        val file = try {
            opening.throwIfCanceled()
            val temporaryFile = File.createTempFile("native-pdf-", ".pdf", cacheDir)
            stagedFile = temporaryFile
            temporaryFile.outputStream().buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    opening.throwIfCanceled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
            temporaryFile
        } finally {
            if (stagingInput.compareAndSet(input, null)) input.close()
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun renderBitmap(
        pageIndex: Int,
        pixelsPerPoint: Float,
        leftPx: Int,
        topPx: Int,
        widthPx: Int,
        heightPx: Int,
    ): Bitmap {
        val document = checkNotNull(renderer) { "No PDF is open" }
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val matrix = Matrix().apply {
                setScale(pixelsPerPoint, pixelsPerPoint)
                postTranslate(-leftPx.toFloat(), -topPx.toFloat())
            }
            document.openPage(pageIndex).use { page ->
                page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    private fun releaseDocument() {
        try {
            renderer?.close()
        } finally {
            renderer = null
            stagedFile?.delete()
            stagedFile = null
        }
    }

    private inline fun <T> pdfResult(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: Exception) {
        Result.failure(error)
    } catch (error: OutOfMemoryError) {
        Result.failure(error)
    }
}
