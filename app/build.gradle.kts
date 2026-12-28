plugins {
    id("com.android.application")
}

android {
    namespace = "ru.smsforward.telegram"
    compileSdk = 37

    defaultConfig {
        applicationId = "ru.smsforward.telegram"
        minSdk = 28
        targetSdk = 37
        versionCode = 9
        versionName = "0.3.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    lint {
        fatal.add("NewApi")
        fatal.add("InlinedApi")
    }

    packaging {
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation("androidx.work:work-runtime:2.11.2")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("io.github.tdlib-android:core:0.1.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
