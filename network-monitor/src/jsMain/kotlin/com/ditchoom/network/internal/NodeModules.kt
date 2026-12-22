package com.ditchoom.network.internal

/**
 * One of Node's own modules, loaded when first asked for and never named in an import, so a browser bundle resolves no `os`.
 * `require` does not exist in an ES module (Kotlin's default output for Node), so `process.getBuiltinModule` (Node 20.16, 22.3
 * and newer) is tried first and `require` answers a CommonJS build on an older Node. The same function is `:socket`'s
 * `nodeModule`: this module sits below `:socket` and cannot call it.
 */
internal fun nodeModule(name: String): dynamic = loadNodeModule(name)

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
