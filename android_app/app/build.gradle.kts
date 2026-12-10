plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.cfclean"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.cfclean"
        // Android 10 (API 29) covers devices released in/after 2020
        minSdk = 29
        targetSdk = 34
        versionCode = 7
        versionName = "1.4.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // Shared secret used to sign every reported result (HMAC-SHA256).
        // Never commit the real value: set the APP_SIGNING_SECRET environment
        // variable (or the GitHub secret of the same name) at build time.
        // It must be identical to the Worker secret set with:
        //   wrangler secret put APP_SIGNING_SECRET
        val appSigningSecret = System.getenv("APP_SIGNING_SECRET")
            ?.takeIf { it.isNotBlank() }
            ?: "CHANGE_ME_APP_SIGNING_SECRET"
        val escapedSecret = appSigningSecret.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "APP_SIGNING_SECRET", "\"$escapedSecret\"")

        // Base URL of the active Cloudflare Worker; injected during local/CI builds.
        val workerBase = System.getenv("CLOUDFLARE_WORKER_BASE")
            ?.takeIf { it.isNotBlank() }
            ?: "https://fetchcfclean.siesmaieli.workers.dev"
        val escapedWorkerBase = workerBase.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "CLOUDFLARE_WORKER_BASE", "\"$escapedWorkerBase\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.4"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation(platform("androidx.compose:compose-bom:2023.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.2")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2023.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
