plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.asm)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// Gradle no longer runs buildSrc's tests by itself; this runs them whenever buildSrc is built, e.g. in CI, and fails
// the build if they fail. Not dependsOn: compiling the tests needs the jar.
tasks.jar {
    finalizedBy(tasks.test)
}
