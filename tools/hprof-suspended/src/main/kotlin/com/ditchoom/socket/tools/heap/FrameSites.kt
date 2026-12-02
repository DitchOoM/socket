package com.ditchoom.socket.tools.heap

import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue
import com.android.tools.smali.dexlib2.iface.value.IntEncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import java.io.File
import java.net.URLClassLoader

/** The annotation the Kotlin compiler puts on every continuation class. */
private const val DEBUG_METADATA = "kotlin.coroutines.jvm.internal.DebugMetadata"

/** Where a continuation class's frames are, read from its `@kotlin.coroutines.jvm.internal.DebugMetadata`. */
sealed interface DebugSite {
    /** [lines] holds the line of each suspension point, label 1 first, in [file], inside [owner].[method]. */
    class Found(
        val file: String,
        val lines: List<Int>,
        val method: String,
        val owner: String,
    ) : DebugSite {
        /**
         * `owner.method(file:line)` for a continuation whose state-machine `label` is [label]: a suspended frame's label
         * names the suspension point it waits at, label 1 the first; its sign bit is set only while the frame runs. Label 0
         * is a frame that has not reached its first suspension point: it is running, or about to.
         */
        fun frameAt(label: Int): String {
            val point = label and Int.MAX_VALUE
            if (point == 0) return "$owner.$method($file, not yet at a suspension point)"
            return "$owner.$method($file:${lines.getOrElse(point - 1) { -1 }})"
        }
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
    override fun siteOf(className: String): DebugSite {
        val type =
            try {
                Class.forName(className, false, loader)
            } catch (absent: ClassNotFoundException) {
                return DebugSite.Missing
            }
        val annotation = type.annotations.firstOrNull { it.annotationClass.java.name == DEBUG_METADATA } ?: return DebugSite.Missing

        fun read(element: String): Any =
            annotation.annotationClass.java
                .getMethod(element)
                .invoke(annotation)
        return DebugSite.Found(
            file = read("f") as String,
            lines = (read("l") as IntArray).toList(),
            method = read("m") as String,
            owner = read("c") as String,
        )
    }
}

/** The metadata of every continuation class in [files], each an `.apk` or a `.dex`, read once. */
class DexSites(
    files: List<File>,
) : FrameSites {
    private val sites: Map<String, DebugSite.Found> = readDex(files)

    override fun siteOf(className: String): DebugSite = sites[className] ?: DebugSite.Missing
}

private fun readDex(files: List<File>): Map<String, DebugSite.Found> {
    val sites = HashMap<String, DebugSite.Found>()
    val annotationType = "L" + DEBUG_METADATA.replace('.', '/') + ";"
    for (file in files) {
        val container = DexFileFactory.loadDexContainer(file, Opcodes.getDefault())
        for (entryName in container.dexEntryNames) {
            val dex = container.getEntry(entryName)?.dexFile ?: continue
            for (type in dex.classes) {
                val annotation = type.annotations.firstOrNull { it.type == annotationType } ?: continue
                val elements = annotation.elements.associate { it.name to it.value }

                // An element the compiler left at its default is absent from the dex.
                fun text(name: String): String = (elements[name] as? StringEncodedValue)?.value.orEmpty()
                val lines = (elements["l"] as? ArrayEncodedValue)?.value.orEmpty().map { (it as IntEncodedValue).value }
                sites[
                    type.type
                        .removePrefix("L")
                        .removeSuffix(";")
                        .replace('/', '.'),
                ] =
                    DebugSite.Found(text("f"), lines, text("m"), text("c"))
            }
        }
    }
    return sites
}

/** The metadata in [sources]: `.apk` and `.dex` files are read as dex, anything else (a jar, a class directory) as classes. */
fun sitesOf(sources: List<File>): FrameSites {
    val (dex, classes) = sources.partition { it.extension == "apk" || it.extension == "dex" }
    val fromDex = DexSites(dex)
    val fromClasses = LoadedSites(URLClassLoader(classes.map { it.toURI().toURL() }.toTypedArray(), FrameSites::class.java.classLoader))
    return FrameSites { name ->
        when (val site = fromDex.siteOf(name)) {
            is DebugSite.Found -> site
            is DebugSite.Missing -> fromClasses.siteOf(name)
        }
    }
}
