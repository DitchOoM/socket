import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// :js-slice -- a NEVER-PUBLISHED probe (owner 2026-12-21): the thinnest connect / send / receive / one HTTP request slice a
// Node program written in TypeScript can call, to find what @JsExport cannot say about our API. No maven-publish, no
// signing, nothing depends on it. Node only: no browser target, no Karma.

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
    js {
        nodejs()
        binaries.executable()
        generateTypeScriptDefinitions()
        compilerOptions {
            target.set("es2015")
            freeCompilerArgs.add("-Xes-long-as-bigint=false")
        }
    }
    sourceSets {
        jsMain.dependencies {
            implementation(project(":tcp"))
            implementation(project(":http"))
            implementation(project(":"))
            implementation(project(":io"))
            implementation(project(":outcome"))
            implementation(project(":address"))
            implementation(project(":sans-io-call"))
            implementation(project(":sans-io"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.buffer)
        }
    }
}
