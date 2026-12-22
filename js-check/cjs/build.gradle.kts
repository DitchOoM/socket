import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// :js-check-cjs: a NEVER-PUBLISHED program that runs the library's Node code from a MODULE_COMMONJS build and exits non-zero when a
// check fails. `:js-check-esm` and `:js-check-cjs` share one source (../src) and differ only in module kind: Kotlin's default
// for Node is ES modules, which have no `require`, and the library used to call it. Nothing depends on this module.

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
        compilerOptions {
            target.set("es2015")
            moduleKind.set(org.jetbrains.kotlin.gradle.dsl.JsModuleKind.MODULE_COMMONJS)
        }
    }
    sourceSets {
        jsMain {
            kotlin.srcDir("../src/jsMain/kotlin")
            dependencies {
                implementation(project(":tcp"))
                implementation(project(":udp"))
                implementation(project(":network-monitor"))
                implementation(project(":"))
                implementation(project(":io"))
                implementation(project(":outcome"))
                implementation(project(":address"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.buffer)
            }
        }
    }
}

// The certificate the check's own TLS server presents: made here with OpenSSL (a CA, and a leaf for localhost and 127.0.0.1 signed
// by it) and trusted through NODE_EXTRA_CA_CERTS, which Node adds to its roots. Nothing outside this run trusts it.
val certDir = layout.buildDirectory.dir("check-certs").get().asFile
val makeCerts by tasks.registering(Exec::class) {
    outputs.dir(certDir)
    commandLine(
        "sh",
        "-c",
        "mkdir -p '$certDir' && cd '$certDir' && " +
            "openssl ecparam -name prime256v1 -genkey -noout -out ca.key && " +
            "openssl req -x509 -new -key ca.key -sha256 -days 2 -subj /CN=js-check-ca -out ca.pem && " +
            "openssl ecparam -name prime256v1 -genkey -noout -out leaf.key && " +
            "openssl req -new -key leaf.key -subj /CN=localhost -out leaf.csr && " +
            "printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n' > san.ext && " +
            "openssl x509 -req -in leaf.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 -sha256 -extfile san.ext -out leaf.pem",
    )
}

val runCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs the MODULE_COMMONJS build of the check program on Node: TLS to a trusted server, UDP bind, interfaces, name lookup."
    // The Node the Kotlin plugin provisions (the one the library's own jsNodeTest runs on), not whatever `node` the machine has first.
    val nodeEnv = rootProject.the<NodeJsEnvSpec>()
    dependsOn(makeCerts, "jsProductionExecutableCompileSync", rootProject.tasks.named("kotlinNodeJsSetup"))
    workingDir(layout.buildDirectory.dir("compileSync/js/main/productionExecutable/kotlin"))
    environment("NODE_EXTRA_CA_CERTS", File(certDir, "ca.pem").path)
    environment("JS_CHECK_CERT", File(certDir, "leaf.pem").path)
    environment("JS_CHECK_KEY", File(certDir, "leaf.key").path)
    commandLine(nodeEnv.executable.get(), "socket-${project.name}.js")
}
tasks.named("check") { dependsOn(runCheck) }
