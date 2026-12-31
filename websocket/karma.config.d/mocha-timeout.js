// The browser test task runs under Mocha's 2 s default; the Node task runs under 30 s (build.gradle.kts).
config.client = config.client || {}
config.client.mocha = Object.assign({}, config.client.mocha, { timeout: 30000 })
