plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.mds08011.stow.wear"
    compileSdk = 34

    defaultConfig {
        // Must match :app so Wear OS Data Layer pairs watch and phone automatically.
        applicationId = "io.github.mds08011.stow"
        minSdk = 30
        targetSdk = 34
        versionCode = 26
        versionName = "2.8.9"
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
            // Side-by-side debug installs match :app's debug suffix and debug keystore.
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            if (System.getenv("STOW_KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":wear-common"))

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.wear:wear:1.3.0")
    implementation("androidx.wear:wear-ongoing:1.0.0")

    // Wear OS Tile
    implementation("androidx.wear.tiles:tiles:1.3.0")
    implementation("androidx.wear.protolayout:protolayout:1.1.0")
    implementation("androidx.wear.protolayout:protolayout-expression:1.1.0")
    implementation("androidx.wear.protolayout:protolayout-material:1.1.0")
    implementation("com.google.guava:guava:31.1-android")

    // Watch-face Complication
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.2.1")

    // Phone <-> Watch Data Layer
    implementation("com.google.android.gms:play-services-wearable:18.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
