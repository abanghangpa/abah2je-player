plugins {
    id("com.android.application")
}

android {
    namespace = "com.zaa.player"
    compileSdk = 35

    defaultConfig {
        // Internal app ID kept from the first version so updates install over it and keep your data
        applicationId = "com.tonton.player"
        minSdk = 21
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    signingConfigs {
        create("release") {
            // the keystore and its password come from GitHub secrets (KEYSTORE_BASE64, KEYSTORE_PASSWORD)
            storeFile = file("release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "tonton"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.core:core:1.13.1") // file sharing (setup backup)
    // Faster, more robust connections (connection reuse, better handling of slow servers)
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    // FFmpeg audio decoders (Dolby AC3/E-AC3, DTS, …) for boxes that can't play them natively
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
}
