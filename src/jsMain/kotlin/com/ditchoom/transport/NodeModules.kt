package com.ditchoom.transport

/**
 * One of Node's own modules (`tls`, `net`, `dns`, `os`, `fs`, `buffer`, `dgram`), loaded when first asked for and never named in
 * an import: a bundler that targets a browser finds no `tls` to resolve, and a page that never calls this never loads one.
 *
 * `require` is a CommonJS name: an ES module (Kotlin's default output for Node) has none, and `js("require('tls')")` is a
 * `ReferenceError` there. `process.getBuiltinModule` (Node 20.16, 22.3 and newer) reads the same modules in both forms, so it is
 * tried first; `require` answers where a CommonJS build runs on an older Node. An ES module on an older Node has neither and
 * says so.
 */
@InternalSocketApi
fun nodeModule(name: String): dynamic = loadNodeModule(name)

private val loadNodeModule: dynamic =
    js(
        "(function (name) {" +
            " var p = typeof process !== 'undefined' ? process : undefined;" +
            " if (p && typeof p.getBuiltinModule === 'function') { var m = p.getBuiltinModule(name); if (m) return m; }" +
            " if (typeof require === 'function') return require(name);" +
            " throw new Error('Node module ' + name + ' cannot be loaded here: ' +" +
            " 'an ES module needs Node 20.16, 22.3 or newer (process.getBuiltinModule)');" +
            " })",
    )
