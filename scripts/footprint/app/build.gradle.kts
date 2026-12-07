buildscript { repositories { google(); mavenCentral() }; dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") } }
plugins { id("com.android.application") version "9.5.1" }
val scenario = providers.gradleProperty("scenario").get()
val bufV = providers.gradleProperty("bufV").getOrElse("6.31.4"); val sockV = providers.gradleProperty("sockV").getOrElse("5.0.0-alpha05"); val coro = "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0"
layout.buildDirectory.set(file("build-$scenario"))
android {
    namespace = "fp.app"
    compileSdk = 37
    defaultConfig { applicationId = "fp.app"; minSdk = 28; targetSdk = 37; versionCode = 1; versionName = "1"
        ndk { abiFilters += "arm64-v8a" } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "extra.pro")
        signingConfig = signingConfigs.getByName("debug") } }
    sourceSets["main"].kotlin.directories.add("src/$scenario/kotlin")
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    when (scenario) {
        "base" -> {}
        "coro" -> implementation(coro)
        "buffer", "bufferstr", "bufferpool" -> implementation("com.ditchoom:buffer:$bufV")
        "codec" -> implementation("com.ditchoom:buffer-codec:$bufV")
        "flow" -> { implementation("com.ditchoom:buffer-flow:$bufV"); implementation(coro) }
        "tcp" -> { implementation("com.ditchoom:socket:$sockV"); implementation(coro) }
        "udp" -> { implementation("com.ditchoom:socket-udp:$sockV"); implementation(coro) }
        "quic" -> { implementation("com.ditchoom:socket-quic-default:$sockV"); implementation(coro) }
        "http" -> { implementation("com.ditchoom:http:$sockV"); implementation("com.ditchoom:socket:$sockV"); implementation(coro) }
        "h3" -> { implementation("com.ditchoom:socket-http3:$sockV"); implementation(coro) }
    }
}
