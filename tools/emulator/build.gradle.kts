// The desktop side of the emulator tests: a simulated head unit that the example app reaches through
// `adb reverse`. run.sh starts it. It is never published.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

sourceSets { main { kotlin.setSrcDirs(listOf("src")) } }

application { mainClass.set("EmulatorTestKt") }

dependencies {
    implementation(project(":aap"))
    implementation(testFixtures(project(":aap")))
}
