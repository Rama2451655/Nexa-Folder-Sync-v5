plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.triovision.foldersync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.triovision.foldersync"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "2.1"

        // ---- Azure app registration settings (change here if needed) ----
        buildConfigField("String", "CLIENT_ID", "\"8fbd7beb-945c-4e8b-b7b8-c83c950f890d\"")
        // "common" = work/school + personal accounts. For a single-tenant app use your Tenant ID.
        buildConfigField("String", "TENANT", "\"64399442-0117-4b7a-bf35-aa468eb0b5bf\"")
        buildConfigField("String", "REDIRECT_URI", "\"folderbridge://auth\"")
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
