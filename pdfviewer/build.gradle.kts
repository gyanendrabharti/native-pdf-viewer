plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.nativepdfviewer"
    compileSdk {
        version = release(37) {
            minorApiLevel = providers.gradleProperty("pdfviewer.sdkMinor").orElse("2").get().toInt()
        }
    }

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
