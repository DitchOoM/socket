rootProject.name = "consumer-smoke"

// -PsourceTree=<path to the checkout>: the consumer compiles against the SOURCE tree (a composite build) and not against the
// published artifacts, so a change in a public signature that breaks what a consumer writes is red in the first minutes of a run,
// not when the artifacts reach validate-artifacts at its very end. Every artifact the consumer names directly is mapped to its project.
val sourceTree = providers.gradleProperty("sourceTree").orNull
if (sourceTree != null) {
    includeBuild(sourceTree) {
        dependencySubstitution {
            substitute(module("com.ditchoom:transport")).using(project(":"))
            substitute(module("com.ditchoom:quic-quiche")).using(project(":quic-quiche"))
            substitute(module("com.ditchoom:http3")).using(project(":http3"))
            substitute(module("com.ditchoom:http")).using(project(":http"))
            substitute(module("com.ditchoom:network-monitor")).using(project(":network-monitor"))
            substitute(module("com.ditchoom:testsuite")).using(project(":testsuite"))
        }
    }
}
