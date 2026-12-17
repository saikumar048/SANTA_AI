plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.javax.inject)
    implementation(libs.okhttp.coroutines)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.okhttp.mockwebserver)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    // The contract lives outside this build: declare it so that changing it reruns the tests.
    val contract = rootDir.resolve("../contract")
    inputs.dir(contract)
    systemProperty("santa.contract", contract.path)
}
