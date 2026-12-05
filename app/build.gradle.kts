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
        // minutes since 2024-01-01: always goes up, even if the CI run counter were ever reset
        versionCode = ((System.currentTimeMillis() / 60_000L) - 28_401_120L).toInt()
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
        // errors stop the build; warnings are reported but don't
        abortOnError = true
        checkReleaseBuilds = true
        textReport = true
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

    // unit tests for the parsing layer (plain JVM; the real org.json replaces Android's stub)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
