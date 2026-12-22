package com.ditchoom.file

private val fsModule: dynamic = js("require('fs')")

private fun makeTempDir(): String = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'replace-mode-'))") as String

/** `replace` keeps the old file's permissions on Node. */
class NodeReplaceKeepsModeTests : ReplaceKeepsModeContract() {
    override fun newDir(): String = makeTempDir()

    override fun modeOf(path: String): Int = (fsModule.lstatSync(path).mode as Int) and 4095

    override fun setMode(
        path: String,
        mode: Int,
    ) {
        fsModule.chmodSync(path, mode)
    }

    override fun makeLink(
        link: String,
        target: String,
    ) {
        fsModule.symlinkSync(target, link)
    }

    override fun isLink(path: String): Boolean = fsModule.lstatSync(path).isSymbolicLink() as Boolean
}
