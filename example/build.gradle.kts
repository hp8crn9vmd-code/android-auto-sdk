plugins {
    id("com.android.application")
}

android {
    namespace = "auto.phone.example"
    compileSdk = 35
    defaultConfig {
        applicationId = "auto.phone.example"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = version.toString()
    }
    buildTypes {
        release {
            // The SDK brings its own R8 rule, so this app has none.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Lets CI install the build. Use your own signing configuration in a real app.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":sdk"))
}
