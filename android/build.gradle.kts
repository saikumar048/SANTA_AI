import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import com.android.build.gradle.BasePlugin
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

// Settings shared by every module, so module files list only what is specific to them.
subprojects {
    plugins.withType<BasePlugin> {
        extensions.configure<CommonExtension<*, *, *, *, *, *>>("android") {
            compileSdk = rootProject.libs.versions.compileSdk.get().toInt()
            defaultConfig {
                minSdk = rootProject.libs.versions.minSdk.get().toInt()
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            if (this is ApplicationExtension) {
                defaultConfig.targetSdk = rootProject.libs.versions.targetSdk.get().toInt()
            }
            lint {
                // Versions are held back on purpose: see libs.versions.toml.
                disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
            }
            packaging.resources.excludes += "/META-INF/{AL2.0,LGPL2.1,LICENSE.md,LICENSE-notice.md}"
        }
    }
    plugins.withType<KotlinBasePlugin> {
        extensions.configure<KotlinBaseExtension> { jvmToolchain(17) }
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging { events("failed") }
    }
}
