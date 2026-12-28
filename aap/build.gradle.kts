// The Android Auto Projection protocol, phone side: framing, TLS, control channel and service
// channels. Pure JVM so it can be unit-tested and driven by a simulated head unit on the desktop.
plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.protobuf)
    `java-library`
    `java-test-fixtures`
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

protobuf {
    protoc { artifact = libs.protoc.get().toString() }
    generateProtoTasks {
        all().configureEach {
            builtins {
                named("java") { option("lite") }
            }
        }
    }
}

dependencies {
    api(libs.protobuf.javalite)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}

java.withSourcesJar()


publishing {
    publications {
        create<MavenPublication>("aap") {
            from(components["java"])
        }
    }
}

(components["java"] as AdhocComponentWithVariants).apply {
    withVariantsFromConfiguration(configurations.testFixturesApiElements.get()) { skip() }
    withVariantsFromConfiguration(configurations.testFixturesRuntimeElements.get()) { skip() }
}
