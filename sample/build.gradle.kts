plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.nativepdfviewer.sample"
    compileSdk {
        version = release(37) {
            minorApiLevel = providers.gradleProperty("pdfviewer.sdkMinor").orElse("2").get().toInt()
        }
    }

    defaultConfig {
        applicationId = "io.github.nativepdfviewer.sample"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":pdfviewer"))
}
