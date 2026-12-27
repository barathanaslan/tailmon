import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing key lives outside the repo (~/.config/tailmon-android/keystore.properties),
// so every build keeps the same key and installs over the previous one.
val keyProps = Properties().apply {
    val f = File(System.getProperty("user.home"), ".config/tailmon-android/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// The address the widget reads by default is the owner's own, so it lives there
// too (source.properties: source=<address> <host name>). It can be changed in the app.
val defaultSource = Properties().apply {
    val f = File(System.getProperty("user.home"), ".config/tailmon-android/source.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}.getProperty("source", "100.64.0.1:8443 my-mac.example.ts.net:8443")

android {
    namespace = "com.bosphorify.tailmon"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bosphorify.tailmon"
        minSdk = 31
        targetSdk = 35
        versionCode = 6
        versionName = "0.4.1"
        buildConfigField("String", "DEFAULT_SOURCE", "\"$defaultSource\"")
    }

    signingConfigs {
        if (keyProps.isNotEmpty()) {
            create("release") {
                storeFile = File(keyProps.getProperty("storeFile"))
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (keyProps.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }
