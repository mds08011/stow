plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.mds08011.stow.watchface"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.mds08011.stow.watchface"
        minSdk = 34
        targetSdk = 34
        versionCode = 27
        versionName = "2.9.0"
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("STOW_KEYSTORE_FILE")
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("STOW_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("STOW_KEY_ALIAS")
                keyPassword = System.getenv("STOW_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            if (System.getenv("STOW_KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}
