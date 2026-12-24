// Read by the browser test task of EVERY module (build.gradle.kts, `karma.config.d`: Kotlin would read it for the root project only).
// Mocha's own 2 s default applies in the browser test tasks (jsBrowserTest, wasmJsBrowserTest), where the Node tasks
// already run under 30 s (build.gradle.kts, `nodejs { testTask { useMocha { timeout = "30s" } } }`). The seeded model
// suites (ScopedReadsModelTests: 500 seeds a test) run in common code, on every platform, in about a second on a fast
// runner and past 2 s on a slow shared one (run 48051550910, EPYC 7763: three of them failed on the lid, not on a byte).
config.client = config.client || {}
config.client.mocha = Object.assign({}, config.client.mocha, { timeout: 30000 })
