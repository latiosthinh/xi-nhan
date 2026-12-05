plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.xperia.aidock"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.xperia.aidock"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

// No third-party runtime dependencies; add androidx only when truly needed.
dependencies {
    // Test-only: JUnit for JVM unit tests; real org.json (android.jar stubs throw on JVM).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Test-only: Robolectric for measure/layout of real Android views.
    testImplementation("org.robolectric:robolectric:4.18.1")
}
