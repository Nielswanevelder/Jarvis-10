plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.niel.jarvis"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.niel.jarvis"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        getByName("debug") {
            val pw = System.getenv("KEYSTORE_PASSWORD") ?: ""
            val ks = rootProject.file("jarvis.p12")
            if (pw.isNotEmpty() && ks.exists()) {
                storeFile = ks
                storePassword = pw
                keyAlias = "jarvis"
                keyPassword = pw
                storeType = "pkcs12"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
