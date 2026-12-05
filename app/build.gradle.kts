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
            storeFile = file("release.keystore")
            storePassword = "tontonplayer"
            keyAlias = "tonton"
            keyPassword = "tontonplayer"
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
        // NewPipe Extractor uses java.time / java.nio APIs that older Android versions lack
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources {
            excludes += setOf("META-INF/README.md", "META-INF/CHANGES", "META-INF/COPYRIGHT",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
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
    // YouTube playback without Google libraries or an API key (GPL-3.0). When YouTube changes and
    // videos stop playing, bumping this version is usually the fix.
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
}
