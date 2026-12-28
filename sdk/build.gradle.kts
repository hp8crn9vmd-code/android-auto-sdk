plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "auto.phone.sdk"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":aap"))
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":aap")))
}

afterEvaluate {
    publishing.publications.create<MavenPublication>("release") {
        artifactId = "android-auto-sdk"
        from(components["release"])
    }
}
