plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android { namespace = "com.santa.core.data" }

dependencies {
    api(project(":domain"))
    implementation(project(":core:network"))
    implementation(libs.androidx.core)
    implementation(libs.androidx.datastore)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.withType<Test>().configureEach {
    val contract = rootDir.resolve("../contract")
    inputs.dir(contract)
    systemProperty("santa.contract", contract.path)
}
