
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
            // -Pslice.long=true: Long as a JS bigint in exported declarations (experimental language feature), to read its d.ts.
            if (providers.gradleProperty("slice.long").orNull == "true") freeCompilerArgs.addAll("-XXLanguage:+JsAllowLongInExportedDeclarations", "-Xes-long-as-bigint")
            target.set("es2015")
            // CommonJS: the library's Node code calls js("require('tls')") (10 files), which is a ReferenceError in an ES module
            // (Kotlin 2.5's default output). -Pslice.esm=true builds the ES-module form to reproduce that.
            if (providers.gradleProperty("slice.esm").orNull != "true") moduleKind.set(org.jetbrains.kotlin.gradle.dsl.JsModuleKind.MODULE_COMMONJS)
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

// A probe nobody depends on: the aggregate tasks (`assemble`, `check`, `build`, `allTests`) of the whole build do not run it, so building
// the repository costs nothing for it. Ask for it by name: `./gradlew :js-slice:jsProductionExecutableCompileSync`.
listOf("assemble", "check", "allTests").forEach { lifecycle ->
    tasks.matching { it.name == lifecycle }.configureEach { setDependsOn(emptyList<Any>()) }
}
