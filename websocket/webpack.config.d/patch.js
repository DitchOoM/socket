// Node built-ins the browser bundle can never provide: Kotlin/JS emits require("zlib") (the Node inflater) and the
// socket module's Node actuals require net/tls/fs/os; webpack resolves them at bundle time even for code a page never runs.
config.resolve = config.resolve || {}
config.resolve.alias = Object.assign({}, config.resolve.alias, {
    dns: false,
    fs: false,
    net: false,
    os: false,
    tls: false,
    util: false,
    zlib: false,
})
