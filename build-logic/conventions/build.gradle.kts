// The layering convention plugin (`com.ditchoom.conventions`): ordered layer groups, explicit same-group peers, a
// split-package task and the runtime-graph check, declared per module in its own build file.
//
// An included build of socket, applied through settings.gradle.kts pluginManagement. NOT published: nothing here sets up
// publishing; publishing for the other repos waits for the owner (alpha10 plan C8/O8).
plugins {
    `kotlin-dsl`
    id("org.jlleitschuh.gradle.ktlint")
}

gradlePlugin {
    plugins {
        register("conventions") {
            id = "com.ditchoom.conventions"
            implementationClass = "com.ditchoom.conventions.ConventionsPlugin"
        }
    }
}

dependencies {
    testImplementation(gradleTestKit())
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // TestKit runs real Gradle builds: keep them off the parent build's output and cache.
    systemProperty(
        "conventions.testkit.dir",
        layout.buildDirectory
            .dir("testkit")
            .get()
            .asFile.path,
    )
}
