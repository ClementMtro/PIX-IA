plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.pixia.litertserver"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.pixia.litertserver"
        minSdk = 26
        // Kept at 34: 35+ forces edge-to-edge on the WebView and 37 restricts local network access.
        targetSdk = 34
        // Each CI build must be installable over the previous one.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 0
        versionCode = 100 + build
        versionName = "1.1.$build"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = System.getenv("KEYSTORE_FILE")?.let { file(it) }
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "pixia"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            // Without the keystore (forks, local builds), fall back to the machine's debug key.
            signingConfig = signingConfigs.getByName(if (System.getenv("KEYSTORE_FILE") != null) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-ktx:1.13.1")

    // Ktor Server (CIO pour une très faible consommation RAM sur Android)
    val ktorVersion = "3.6.3"
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-cors:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")

    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("junit:junit:4.13.2")
}
