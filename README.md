# Native PDF Viewer for Android

Add a PDF reader to an Android screen with `pdfView.load(uri)`. The Kotlin view uses Android's [platform PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer), so rendering uses the implementation provided by the device.

- Continuous vertical scrolling across pages of different sizes
- Two-finger zoom around the gesture midpoint, plus panning and a live page counter
- Background rendering of visible pages and zoom tiles with a memory-bounded bitmap cache
- Local files and `content://` URIs from Android's document picker, with loading and error callbacks

## Run the sample

Open this folder in Android Studio Rabbit 2 or newer. Install Android SDK Platform **37.2** and SDK Build-Tools **36.0.0** in **Tools → SDK Manager**. Use Studio's embedded Gradle JDK or JDK 21. Select the **sample** configuration and run it. The app generates a demo with three differently sized pages. Use **Open PDF** to try a file of your own.

The project uses AGP 9.5.3, Gradle 9.6.0, and Kotlin support built into AGP. Both modules compile against SDK 37.2. The sample targets API 37, and the library supports API 23 and up.

On macOS or Linux, run `./gradlew :sample:assembleDebug`. On Windows, run `gradlew.bat :sample:assembleDebug`.

## Add the viewer to an app

Add the `pdfviewer` directory to your Gradle project and include `include(":pdfviewer")` in `settings.gradle.kts`. Use the `com.android.library` plugin version configured in your project's root. In the app module, add the project dependency.

```kotlin
dependencies {
    implementation(project(":pdfviewer"))
}
```

Give the viewer a bounded width and height in your layout.

```xml
<io.github.nativepdfviewer.NativePdfView
    xmlns:android="http://schemas.android.com/apk/res/android"
    android:id="@+id/pdfView"
    android:layout_width="match_parent"
    android:layout_height="match_parent" />
```

Call `load` on the main thread with a readable URI.

```kotlin
binding.pdfView.load(pdfUri)
```

The page counter is visible by default. Use `showPageNumber` to hide it, `onPageChanged` to drive a custom counter, and `scrollToPage(pageNumber)` to jump to a page. Page numbers start at 1. Use `onLoadStateChanged` for progress and errors, and `clear()` to release the current document. If you keep a document-picker URI across app restarts, retain its read grant as shown in the sample.

In a Compose screen, host the same view with `AndroidView`. The key recreates the viewer when the document URI changes.

```kotlin
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.nativepdfviewer.NativePdfView

@Composable
fun PdfScreen(uri: Uri, modifier: Modifier = Modifier) {
    key(uri) {
        AndroidView(
            factory = { context -> NativePdfView(context).apply { load(uri) } },
            modifier = modifier.fillMaxSize(),
        )
    }
}
```

## Check 16 KB memory page support

The viewer packages Kotlin bytecode and uses the platform renderer. The sample APK, AAB and library AAR should contain zero bundled `.so` files. The GitHub build checks all three archives and verifies release APK alignment using `zipalign -c -P 16 4`. When integrating the library, verify the finished app as well, since its other dependencies can add native libraries. [Android's 16 KB page-size guide](https://developer.android.com/guide/practices/page-sizes)

For a runtime check, run the sample on an Android emulator or device with a 16 KB memory page size. Confirm that `adb shell getconf PAGE_SIZE` returns `16384`. Open a local PDF from the picker, scroll through it, pinch in and out, and confirm the page counter and sharp rendering after zoom.

## License

[Apache License 2.0](LICENSE)
