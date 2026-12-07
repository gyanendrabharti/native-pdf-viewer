package io.github.nativepdfviewer.sample

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.github.nativepdfviewer.NativePdfView
import io.github.nativepdfviewer.PdfLoadState
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val demoExecutor = Executors.newSingleThreadExecutor()
    private lateinit var viewer: NativePdfView
    private lateinit var status: View
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private var selectedDocument: Uri? = null
    private var pageToRestore = 1
    private var demoFile: File? = null
    private var demoRequest = 0

    private val preferences by lazy { getSharedPreferences("sample", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        configureSystemBars(findViewById(R.id.root))
        viewer = findViewById(R.id.pdf_view)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        message = findViewById(R.id.status_message)
        viewer.onLoadStateChanged = { state ->
            when (state) {
                PdfLoadState.Idle -> showStatus(R.string.empty_pdf)
                PdfLoadState.Loading -> showStatus(R.string.loading_pdf, loading = true)
                is PdfLoadState.Ready -> {
                    status.visibility = View.GONE
                    if (pageToRestore > 1 && state.pageCount > 0) {
                        viewer.scrollToPage(pageToRestore.coerceAtMost(state.pageCount))
                    }
                    pageToRestore = 1
                }
                is PdfLoadState.Error -> showStatus(R.string.open_failed)
            }
        }

        findViewById<View>(R.id.open_pdf).setOnClickListener { openDocumentPicker() }
        findViewById<View>(R.id.open_demo).setOnClickListener {
            rememberSelection(null)
            showDemo()
        }

        // A selection without a persisted grant is still useful across configuration changes.
        val previousUri = if (savedInstanceState != null) {
            savedInstanceState.getString(KEY_URI)
        } else {
            preferences.getString(KEY_URI, null)
        }
        val previousPage = savedInstanceState?.getInt(KEY_PAGE, 1) ?: preferences.getInt(KEY_PAGE, 1)
        if (previousUri == null) {
            showDemo(previousPage)
        } else {
            showDocument(Uri.parse(previousUri), previousPage)
        }
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars(root: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(lightBars, lightBars)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safeArea = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
        root.requestApplyInsets()
    }

    @Suppress("DEPRECATION")
    private fun openDocumentPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
        }
        try {
            startActivityForResult(intent, REQUEST_OPEN_PDF)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("This sample uses the platform Activity without AndroidX.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN_PDF || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val persisted = try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            uri
        } catch (_: SecurityException) {
            null
        }
        rememberSelection(persisted)
        showDocument(uri)
    }

    private fun rememberSelection(uri: Uri?) {
        val previous = preferences.getString(KEY_URI, null)
        if (previous != null && previous != uri?.toString()) {
            try {
                contentResolver.releasePersistableUriPermission(Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // The document provider may already have revoked access.
            }
        }
        preferences.edit().putString(KEY_URI, uri?.toString()).putInt(KEY_PAGE, 1).apply()
    }

    private fun showDocument(uri: Uri, page: Int = 1) {
        demoRequest++
        selectedDocument = uri
        pageToRestore = page
        viewer.load(uri)
    }

    private fun showDemo(page: Int = 1) {
        selectedDocument = null
        pageToRestore = page
        val existing = demoFile
        if (existing != null && existing.exists()) {
            viewer.load(Uri.fromFile(existing))
            return
        }

        val request = ++demoRequest
        viewer.clear()
        showStatus(R.string.loading_pdf, loading = true)
        demoExecutor.execute {
            val file = try {
                createDemoPdf(cacheDir)
            } catch (_: IOException) {
                null
            }
            runOnUiThread {
                if (isDestroyed || request != demoRequest) {
                    file?.delete()
                } else if (file == null) {
                    showStatus(R.string.demo_failed)
                } else {
                    demoFile = file
                    viewer.load(Uri.fromFile(file))
                }
            }
        }
    }

    private fun showStatus(text: Int, loading: Boolean = false) {
        message.setText(text)
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        status.visibility = View.VISIBLE
    }

    override fun onPause() {
        super.onPause()
        // Save a page for the demo or a document that still has a persisted URI.
        if (preferences.getString(KEY_URI, null) == selectedDocument?.toString()) {
            preferences.edit().putInt(KEY_PAGE, activePage()).apply()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_URI, selectedDocument?.toString())
        outState.putInt(KEY_PAGE, activePage())
    }

    private fun activePage(): Int = viewer.currentPage.takeIf { it > 0 } ?: pageToRestore

    override fun onDestroy() {
        viewer.onLoadStateChanged = null
        viewer.clear()
        demoExecutor.shutdownNow()
        demoFile?.delete()
        super.onDestroy()
    }

    private companion object {
        const val REQUEST_OPEN_PDF = 1
        const val KEY_URI = "document_uri"
        const val KEY_PAGE = "page"
    }
}
