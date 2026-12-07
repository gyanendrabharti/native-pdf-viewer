package io.github.nativepdfviewer.sample

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.File

private const val MARGIN = 56f
private val ink = Color.rgb(20, 38, 36)
private val teal = Color.rgb(0, 103, 93)
private val muted = Color.rgb(69, 91, 87)
private val rule = Color.rgb(196, 215, 210)

internal fun createDemoPdf(cacheDir: File): File {
    val file = File.createTempFile("native-pdf-viewer-demo-", ".pdf", cacheDir)
    var wroteFile = false
    try {
        val document = PdfDocument()
        try {
            document.addPage(1, 595, 842) { canvas, paint ->
                canvas.text(paint, "Try the PDF viewer", 116f, 34f, bold = true)
                canvas.text(paint, "A three-page document with mixed page sizes.", 150f, 15f, muted)

                canvas.text(paint, "Scroll", 232f, 20f, bold = true)
                canvas.text(paint, "Swipe up to continue to the landscape page.", 260f, 14f, muted)
                canvas.text(paint, "Zoom", 322f, 20f, bold = true)
                canvas.text(paint, "Spread two fingers and drag to move around the page.", 350f, 14f, muted)
                canvas.text(paint, "Check your position", 412f, 20f, bold = true)
                canvas.text(paint, "The page counter follows you as you scroll.", 440f, 14f, muted)
                canvas.text(paint, "Choose Open PDF in the toolbar to try your own file.", 524f, 14f, teal)
            }
            document.addPage(2, 842, 595) { canvas, paint ->
                canvas.text(paint, "Zoom into the grid", 116f, 34f, bold = true)
                canvas.text(paint, "Pinch near an edge and pan at the new zoom level.", 150f, 15f, muted)

                val gridTop = 220f
                val gridStep = 28f
                for (column in 0..26) {
                    val x = MARGIN + column * gridStep
                    paint.color = if (column % 2 == 0) muted else rule
                    paint.strokeWidth = 0.7f
                    canvas.drawLine(x, gridTop, x, gridTop + 8 * gridStep, paint)
                    if (column % 2 == 0) {
                        canvas.text(paint, (column / 2).toString(), gridTop - 8f, 9f, muted, x = x)
                    }
                }
                for (row in 0..8) {
                    val y = gridTop + row * gridStep
                    paint.color = if (row % 2 == 0) muted else rule
                    paint.strokeWidth = 0.7f
                    canvas.drawLine(MARGIN, y, MARGIN + 26 * gridStep, y, paint)
                }
            }
            document.addPage(3, 540, 720) { canvas, paint ->
                canvas.text(paint, "Check the small text", 116f, 34f, bold = true)
                canvas.text(paint, "Zoom in to compare the three sizes below.", 150f, 15f, muted)

                canvas.text(paint, "12 pt  |  Pinch to bring this line into focus.", 234f, 12f)
                canvas.text(paint, "10 pt  |  Drag to see how the text moves with the page.", 262f, 10f)
                canvas.text(paint, "8 pt  |  Zoom out again and scroll back to the previous page.", 286f, 8f)
            }
            file.outputStream().buffered().use(document::writeTo)
        } finally {
            document.close()
        }
        wroteFile = true
        return file
    } finally {
        if (!wroteFile) file.delete()
    }
}

private fun PdfDocument.addPage(
    number: Int,
    width: Int,
    height: Int,
    draw: (Canvas, Paint) -> Unit,
) {
    val page = startPage(PdfDocument.PageInfo.Builder(width, height, number).create())
    try {
        val canvas = page.canvas
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(Color.WHITE)
        canvas.text(paint, "Native PDF Viewer demo", 65f, 12f, teal, bold = true)
        draw(canvas, paint)

        paint.color = rule
        paint.strokeWidth = 1f
        canvas.drawLine(MARGIN, height - 72f, width - MARGIN, height - 72f, paint)
        canvas.text(paint, "Page $number of 3", height - 50f, 11f, muted)
    } finally {
        finishPage(page)
    }
}

private fun Canvas.text(
    paint: Paint,
    text: String,
    baseline: Float,
    size: Float,
    color: Int = ink,
    bold: Boolean = false,
    x: Float = MARGIN,
) {
    paint.color = color
    paint.textSize = size
    paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    drawText(text, x, baseline, paint)
}
