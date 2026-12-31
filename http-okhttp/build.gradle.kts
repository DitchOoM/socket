import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.ktlint)
    id("com.ditchoom.conventions")
}

layer(LayerGroup.ClientsAndAdapters) {
    // HttpClient and HttpResult are in its signatures; api
    mayUse(":http")
}

// :http-okhttp (com.ditchoom:http-okhttp, package com.ditchoom.http.okhttp): JVM and Android only. An app that uses OkHttp, and so
// Retrofit, Coil or Apollo, sends its calls through the HTTP client by changing one line: `okHttpClient.over(http)`.
// OkHttp is a compileOnly dependency here and nowhere else: the app brings its own (5.5 or later), the core never sees it.
// What an app keeps and loses is the table in docs/docs/http/okhttp.md.
// NOT PUBLISHED YET: the module applies no publishing plugin, so it is neither in socket-bom/published-artifacts.txt nor in the BOM, and no release
// publishes it. The publication commit adds the plugin lines and the "Publishing" block the other modules have, and lists the artifact.

// The version this module is compiled and tested against; the app's own OkHttp must be this one or later (5.x).
val okhttpVersion = providers.gradleProperty("okhttpCompareVersion").get()
val retrofitVersion = "3.0.0"

repositories {
    google {
        content {
            includeGroupAndSubgroups("androidx")
            includeGroupAndSubgroups("com.android")
            includeGroupAndSubgroups("com.google")
        }
    }
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    explicitApi()

    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        publishLibraryVariants("release")
    }
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    compilerOptions {
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("com.ditchoom.http.ExperimentalHttpApi")
            languageSettings.optIn("com.ditchoom.http.InternalHttpApi")
            languageSettings.optIn("com.ditchoom.io.ExperimentalIoApi")
            languageSettings.optIn("com.ditchoom.io.InternalIoApi")
        }
        commonMain.dependencies {
            // api: HttpClient (the argument of `over`) and HttpResult (the cause of what is thrown) are in its signatures.
            api(project(":http"))
        }
        // The one body of code, compiled for both targets: it names only OkHttp, Okio and the JDK, which Android has too.
        jvmMain {
            kotlin.srcDir("src/commonJvmMain/kotlin")
            dependencies { compileOnly("com.squareup.okhttp3:okhttp:$okhttpVersion") }
        }
        androidMain {
            kotlin.srcDir("src/commonJvmMain/kotlin")
            dependencies { compileOnly("com.squareup.okhttp3:okhttp:$okhttpVersion") }
        }
        jvmTest { kotlin.srcDir("../test-shared/http-serving/kotlin") }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation("com.squareup.okhttp3:okhttp:$okhttpVersion")
            implementation("com.squareup.okhttp3:mockwebserver3:$okhttpVersion")
            implementation("com.squareup.okhttp3:okhttp-tls:$okhttpVersion")
            implementation("com.squareup.retrofit2:retrofit:$retrofitVersion")
            implementation("com.squareup.retrofit2:converter-scalars:$retrofitVersion")
            implementation(project(":tcp"))
        }
    }
}

android {
    compileSdk = 37
    (this as com.android.build.api.dsl.LibraryExtension)
        .sourceSets
        .getByName("main")
        .manifest
        .srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 28
    }
    namespace = "com.ditchoom.http.okhttp"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

ktlint {
    verbose.set(true)
    outputToConsole.set(true)
    android.set(true)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
