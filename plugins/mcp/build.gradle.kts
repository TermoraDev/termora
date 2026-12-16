plugins {
    alias(libs.plugins.kotlin.jvm)
}


project.version = "0.0.2"


dependencies {
    testImplementation(kotlin("test"))
    testImplementation(project(":"))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)

    compileOnly(project(":"))
}


apply(from = "$rootDir/plugins/common.gradle.kts")
