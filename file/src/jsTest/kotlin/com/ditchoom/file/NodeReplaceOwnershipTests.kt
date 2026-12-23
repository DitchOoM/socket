package com.ditchoom.file

private val nodeFs: dynamic = js("require('fs')")

/** `replace` and ownership on Node; see [ReplaceOwnershipContract] for how a case is set up. */
class NodeReplaceOwnershipTests : ReplaceOwnershipContract() {
    override fun env(name: String): String = js("(process.env[name] || '')") as String

    override fun ownershipOf(path: String): Triple<Long, Long, Int> {
        val st = nodeFs.lstatSync(path)
        return Triple((st.uid as Number).toLong(), (st.gid as Number).toLong(), (st.mode as Int) and 511)
    }

    override fun namesIn(dir: String): List<String> {
        val names = nodeFs.readdirSync(dir)
        return List(names.length as Int) { names[it] as String }
    }
}
