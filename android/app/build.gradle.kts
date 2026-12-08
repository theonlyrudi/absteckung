plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val keystoreFile: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "de.gnss.absteckung"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.gnss.absteckung"
        minSdk = 29
        targetSdk = 35
        versionCode = runNumber
        versionName = "1.$runNumber"
    }

    signingConfigs {
        create("release") {
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASS")
                keyAlias = "absteckung"
                keyPassword = System.getenv("KEYSTORE_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystoreFile != null) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Die Web-App (index.html usw. im Repo-Hauptordner) wird beim Bauen als Asset eingebunden
    sourceSets {
        getByName("main") { assets.srcDir("build/webassets") }
    }
}

val copyWeb by tasks.registering(Copy::class) {
    from(rootProject.file("..")) {
        include("index.html", "leaflet.js", "leaflet.css", "icon-192.png", "icon-512.png")
    }
    into(layout.buildDirectory.dir("webassets"))
}
tasks.named("preBuild") { dependsOn(copyWeb) }

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
}
