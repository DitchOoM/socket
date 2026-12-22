// Used by scripts/run-one-test.sh: writes the JVM test launch of a module's jvmTest (class path and JVM arguments) to -PlaunchOut.
allprojects {
    afterEvaluate {
        if (path == providers.gradleProperty("launchModule").orNull) {
            tasks.register("printJvmTestLaunch") {
                doLast {
                    val test = tasks.getByName("jvmTest") as org.gradle.api.tasks.testing.Test
                    val out = java.io.File(providers.gradleProperty("launchOut").get())
                    out.resolve("classpath.txt").writeText(test.classpath.asPath)
                    out.resolve("jvm-args.txt").writeText(test.allJvmArgs.joinToString("\n"))
                    out.resolve("workdir.txt").writeText(test.workingDir.absolutePath)
                }
            }
        }
    }
}
