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
            // Only use the keystore if the password and the "jarvis" key really work;
            // otherwise fall back to the default debug key so the build never breaks.
            val usable = pw.isNotEmpty() && ks.exists() && try {
                val store = java.security.KeyStore.getInstance("PKCS12")
                ks.inputStream().use { store.load(it, pw.toCharArray()) }
                store.getKey("jarvis", pw.toCharArray()) != null
            } catch (e: Exception) {
                false
            }
            if (usable) {
                storeFile = ks
                storePassword = pw
                keyAlias = "jarvis"
                keyPassword = pw
                storeType = "pkcs12"
                println("SIGNING: using jarvis.p12")
            } else {
                println("SIGNING: jarvis.p12 not usable (missing file, wrong KEYSTORE_PASSWORD or key); using the default debug key")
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
