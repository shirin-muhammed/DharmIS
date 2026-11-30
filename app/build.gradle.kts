plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Push is switched on only when the Firebase file is present, so the build never breaks without it.
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

android {
    namespace = "co.ocaana.dharmis"
    compileSdk = 34
    defaultConfig {
        applicationId = "co.ocaana.dharmis"
        minSdk = 24
        targetSdk = 34
        // The release workflow passes its run number, so the app knows which build it is.
        val buildNo = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionCode = buildNo
        buildConfigField("int", "BUILD_NUMBER", "$buildNo")
        versionName = "0.1.0"
        // Empty until the OCAANA server has the RRT endpoints; reports then stay "Waiting to send" on the phone.
        buildConfigField("String", "API_BASE", "\"https://tagit.co.in/ocaana-control/\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // One fixed key from the DHARMIS_KEYSTORE secret, so each build installs over the last. Without it Gradle makes a throwaway debug key.
    val ks = System.getenv("DHARMIS_KS")
    if (ks != null) signingConfigs.create("fixed") { storeFile = file(ks); storePassword = System.getenv("DHARMIS_KS_PASS"); keyAlias = "dharmis"; keyPassword = System.getenv("DHARMIS_KS_PASS") }
    buildTypes {
        release { isMinifyEnabled = false }
        debug { signingConfigs.findByName("fixed")?.let { signingConfig = it } }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation(platform("com.google.firebase:firebase-bom:33.4.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.osmdroid:osmdroid-android:6.1.18")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
}
