plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.santa.app"
    defaultConfig {
        applicationId = "com.santa.app"
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    buildTypes {
        debug {
            // 10.0.2.2 is the development machine as seen from the Android emulator.
            buildConfigField("String", "DEFAULT_BACKEND_URL", "\"http://10.0.2.2:8000\"")
            buildConfigField("boolean", "ALLOW_CLEARTEXT", "true")
        }
        release {
            // Signing and R8 arrive in Phase 8.
            buildConfigField("String", "DEFAULT_BACKEND_URL", "\"\"")
            buildConfigField("boolean", "ALLOW_CLEARTEXT", "false")
        }
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":core:data"))
    implementation(project(":core:ui"))
    implementation(project(":feature:assistant"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:permissions"))
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    debugImplementation(libs.compose.ui.tooling)
}
