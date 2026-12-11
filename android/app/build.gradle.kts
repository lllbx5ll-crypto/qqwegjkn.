plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}
android {
    namespace = "dev.nexbots.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.nexbots.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 19
        versionName = "2.0.19"
        val relayHost = System.getenv("NX_RELAY_HOST").orEmpty()
        require(relayHost.isEmpty() || Regex("[a-z0-9-]{1,63}\\.onrender\\.com").matches(relayHost)) { "Invalid relay host" }
        resValue("string", "nx_relay_host", relayHost)
    }
    // A single TEST debug key keeps the Firebase SHA fingerprints stable between builds.
    // Never commit app/debug.keystore; keep it private. Release/Play needs its own key.
    signingConfigs {
        create("production") {
            val keyPath = System.getenv("NX_SIGNING_PATH")
            if (!keyPath.isNullOrBlank()) {
                storeFile = file(keyPath)
                storePassword = System.getenv("NX_SIGNING_PASSWORD")
                keyAlias = "nexbots"
                keyPassword = System.getenv("NX_SIGNING_PASSWORD")
            }
        }
        getByName("debug") {
            val testKey = file("debug.keystore")
            if (testKey.exists()) {
                storeFile = testKey
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        release {
            if (!System.getenv("NX_SIGNING_PATH").isNullOrBlank()) signingConfig = signingConfigs.getByName("production")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation(platform("com.google.firebase:firebase-bom:35.0.2"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
}
