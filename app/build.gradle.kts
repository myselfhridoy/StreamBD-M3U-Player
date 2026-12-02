plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.streambd.iptv"
    compileSdk = 34

    defaultConfig {
        applicationId = "streambdiptv.player"
        minSdk = 24
        targetSdk = 34
        // ভার্সন আসে GitHub Release-এর ট্যাগ থেকে (v1.2.3 -> -PVERSION_NAME=1.2.3); লোকাল/ডিবাগে ডিফল্ট 1.0.0।
        // versionCode = major*10000 + minor*100 + patch  (1.0.1 -> 10001, 1.2.3 -> 10203)। প্রতি রিলিজে বাড়ে।
        val vName = (project.findProperty("VERSION_NAME") as String?)?.trim().orEmpty().ifEmpty { "1.0.0" }
        val vParts = vName.split(".").map { it.toIntOrNull() ?: 0 }
        versionCode = vParts.getOrElse(0) { 0 } * 10000 + vParts.getOrElse(1) { 0 } * 100 + vParts.getOrElse(2) { 0 }
        versionName = vName
        
        buildConfigField("String", "ENCODED_API", "\"aHR0cHM6Ly9zdHJlYW1iZC1hY3RpdmF0aW9uLXNlcnZlci5zdHJlYW1iZGlwdHYud29ya2Vycy5kZXY=\"")
        buildConfigField("boolean", "ACTIVATION_ENABLED", "true")

        // FFmpeg নেটিভ লাইব্রেরি শুধু TV box/ফোনের ABI-র জন্য (x86 বাদ), APK ছোট রাখতে
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("release") {
            val ks = System.getenv("KEYSTORE_PATH")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (System.getenv("KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    
    // ★ ফিক্স: 2.8.2 থেকে 2.7.0 এ ডাউনগ্রেড করা হলো
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    
    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.tv:tv-material:1.0.0")

    // DI
    implementation("com.google.dagger:hilt-android:2.51.1")
    kapt("com.google.dagger:hilt-android-compiler:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Room
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Net
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Magnet/torrent প্লে (API 24-সামঞ্জস্য: 2.1.0-39 নয়)
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-38")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-38")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-38")

    // Media3
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.3.1")
    // ★ নতুন: RTSP (rtsp://) ও RTMP (rtmp://) স্ট্রিম
    implementation("androidx.media3:media3-exoplayer-rtsp:1.3.1")
    implementation("androidx.media3:media3-datasource-rtmp:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.3.1")
    // ★ নতুন: নিজেদের বিল্ড করা FFmpeg অডিও ডিকোডার (AC-3, E-AC-3, DTS, TrueHD ...), LGPL
    implementation(files("libs/lib-decoder-ffmpeg-release.aar"))

    implementation("io.coil-kt:coil-compose:2.6.0")

    // ★ নতুন: Add-on সিস্টেম (JS ইঞ্জিন + HTML পার্সার)
    implementation("io.github.dokar3:quickjs-kt:1.0.0-alpha13")
    implementation("org.jsoup:jsoup:1.15.4")

    debugImplementation("androidx.compose.ui:ui-tooling")

    // ইউনিট টেস্ট (./gradlew testDebugUnitTest)। org.json আলাদা দেওয়া দরকার, কারণ Android-এর নিজের org.json টেস্টে স্টাব মাত্র।
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

kapt { correctErrorTypes = true }

