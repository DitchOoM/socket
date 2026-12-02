package com.ditchoom.socket.tools.heap

import java.io.File

/** Where a continuation class's frames are, read from its `@kotlin.coroutines.jvm.internal.DebugMetadata`. */
sealed interface DebugSite {
    /** [lines] holds the line of each suspension point, label 1 first, in [file], inside [owner].[method]. */
    class Found(
        val file: String,
        val lines: List<Int>,
        val method: String,
        val owner: String,
    ) : DebugSite {
        /** `owner.method(file:line)` for a continuation whose state-machine `label` is [label]. */
        fun frameAt(label: Int): String = TODO()
    }

    /** The class carries no debug metadata, or no source given to the analyzer holds it. */
    data object Missing : DebugSite
}

/** Debug metadata by continuation class name. */
fun interface FrameSites {
    fun siteOf(className: String): DebugSite
}

/** The metadata of the classes [loader] loads, read without initializing them. */
class LoadedSites(
    private val loader: ClassLoader,
) : FrameSites {
    override fun siteOf(className: String): DebugSite = TODO()
}

/** The metadata in [sources]: `.apk` and `.dex` files are read as dex, anything else (a jar, a class directory) as classes. */
fun sitesOf(sources: List<File>): FrameSites = TODO()
