plugins { kotlin("multiplatform") version "2.4.21" }
val scenario = providers.gradleProperty("scenario").get()
val bufV = providers.gradleProperty("bufV").getOrElse("6.31.4"); val sockV = providers.gradleProperty("sockV").getOrElse("5.0.0-alpha05"); val coro = "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0"
layout.buildDirectory.set(file("build-$scenario"))
kotlin {
    iosArm64 { binaries.framework { baseName = "Probe" } }
    js(IR) { nodejs(); binaries.executable() }
    sourceSets {
        commonMain {
            kotlin.srcDir("src/$scenario")
            dependencies {
                when (scenario) {
                    "base" -> {}
                    "coro" -> implementation(coro)
                    "buffer", "bufferstr" -> implementation("com.ditchoom:buffer:$bufV")
                    "tcp" -> { implementation("com.ditchoom:socket:$sockV"); implementation(coro) }
                    "quic" -> { implementation("com.ditchoom:socket-quic-default:$sockV"); implementation(coro) }
                    "http" -> { implementation("com.ditchoom:http:$sockV"); implementation("com.ditchoom:socket:$sockV"); implementation(coro) }
                    "h3" -> { implementation("com.ditchoom:socket-http3:$sockV"); implementation(coro) }
                }
            }
        }
        jsMain { kotlin.srcDir("src/jsentry") }
    }
}
