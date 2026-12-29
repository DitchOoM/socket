package com.ditchoom.conventions

import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import javax.inject.Inject

/**
 * Unpacks the commonMain klib of each Kotlin metadata jar in [metadataJars] to `<outputDir>/<jar name>/commonMain`: what a tool that reads
 * common declarations needs of a published library, without the metadata class path of a source set, which builds every project on it.
 */
@CacheableTask
abstract class UnpackCommonKlibs : DefaultTask() {
    @get:Classpath
    abstract val metadataJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    protected abstract val archives: ArchiveOperations

    @get:Inject
    protected abstract val fileSystem: FileSystemOperations

    @TaskAction
    fun unpack() {
        fileSystem.sync {
            into(outputDir)
            for (jar in metadataJars) {
                from(archives.zipTree(jar)) {
                    include("commonMain/**")
                    into(jar.nameWithoutExtension)
                }
            }
        }
    }

    companion object {
        /** Where the klib of [jar] is under the output folder; a jar without a common source set has none there. */
        fun klibOf(jar: java.io.File): String = "${jar.nameWithoutExtension}/commonMain"
    }
}
