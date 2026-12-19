import com.ditchoom.conventions.LayerGroup
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.ditchoom.conventions")
}

layer(LayerGroup.Support) {
    // FaultSchedule, which the fixture FakeDatagramLink is built on; api
    mayUse(":testkit")
}

// :quic-quiche-testfixture is the shared QUIC test fixture: VirtualPair (a real quiche client and server on one thread and one
// virtual clock, quiche's own clock included), the link between them (FakeDatagramLink, on the testkit's FaultSchedule) and the
// core test support they stand on, for the tests of the modules above QUIC (HTTP/3, WebTransport) to run over real quiche in
// virtual time. It is NEVER published: it applies no publishing plugin, and a consumer is a test configuration.
//
// It holds no source. The fixture IS :quic-quiche's own test classes (src/coreTest and its platform actuals), compiled once
// there, where K/N, Android and the JVM all compile them; this module makes them one dependency for a JVM test compilation,
// and names the paths that compilation needs as friend paths (`friendClasses`), because the fixture and the core it drives
// are `internal`. A consumer adds, in its own build script:
//
//     evaluationDependsOn(":quic-quiche-testfixture")
//     compileTestKotlinJvm / the jvmTest KotlinCompile task:
//         friendPaths.from(project(":quic-quiche-testfixture").extra["friendClasses"])
//
// JVM only: the fixture's platform actuals (CorePlatform) are in jvmTest, and Kotlin/Native and Android consumers reach the
// same classes by compiling src/coreTest themselves, as :quic-quiche's own tests do.

evaluationDependsOn(":quic-quiche")

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

val quicheJvm = project(":quic-quiche").extensions.getByType<KotlinMultiplatformExtension>().targets.getByName("jvm")
val quicheMain = quicheJvm.compilations.getByName("main")
val quicheTest = quicheJvm.compilations.getByName("test")

val fixtureClasses: FileCollection = files(quicheTest.output.classesDirs)
val friendClasses: FileCollection = files(quicheMain.output.classesDirs, quicheTest.output.classesDirs)
extra["friendClasses"] = friendClasses

dependencies {
    api(project(":quic-quiche"))
    api(project(":testkit"))
    // The core's own classes by path, beside the project dependency (a jar): a friend path names a directory, so the compile that
    // sees `internal` declarations must read them from the same one.
    api(files(quicheMain.output.classesDirs))
    api(fixtureClasses)
    // The test certificates the fixture serves (certs/pinned.crt), read from the classpath.
    api(files(quicheTest.output.resourcesDir).builtBy(":quic-quiche:jvmTestProcessResources"))
    api(kotlin("test"))
}
