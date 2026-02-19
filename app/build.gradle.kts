plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.smart_assistant_android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.smart_assistant_android"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)

    // 网络请求
    implementation("com.squareup.okhttp3:okhttp:4.9.3")

    // sherpa-onnx (keyword spotting)
    implementation("com.github.k2-fsa:sherpa-onnx:v1.12.24")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
