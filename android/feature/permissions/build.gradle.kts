plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.santa.feature.permissions"
    buildFeatures { compose = true }
}

dependencies { implementation(project(":core:ui")) }
