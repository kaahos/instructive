package instructive.release

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.zip.ZipFile

/**
 * Checks the staged repository holds what Maven Central requires of each module (jar,
 * sources, javadoc, POM, MD5 and SHA-1 checksums, and signatures when they are required)
 * and that the agent jar bundles the recording module and embeds exactly the expected
 * native libraries.
 */
abstract class VerifyStaging : DefaultTask() {
    @get:InputDirectory
    abstract val staging: DirectoryProperty

    @get:Input
    abstract val groupId: Property<String>

    @get:Input
    abstract val version: Property<String>

    @get:Input
    abstract val artifactIds: ListProperty<String>

    /** The artifact whose jar must hold the native libraries. */
    @get:Input
    abstract val agentArtifactId: Property<String>

    @get:Input
    abstract val nativePlatforms: ListProperty<String>

    @get:Input
    abstract val requireSignatures: Property<Boolean>

    @get:Input
    abstract val allowSnapshot: Property<Boolean>

    @TaskAction
    fun verify() {
        val problems = mutableListOf<String>()
        val version = version.get()
        if (version.endsWith("-SNAPSHOT")) {
            if (allowSnapshot.get()) {
                logger.warn("Version $version is a snapshot: Maven Central will refuse it; set -Pinstructive.version to release.")
            } else {
                problems += "version $version is a snapshot; set -Pinstructive.version"
            }
        }
        val groupDirectory = staging.get().asFile.resolve(groupId.get().replace('.', '/'))
        var signed = 0
        var unsigned = 0
        for (artifactId in artifactIds.get()) {
            val directory = groupDirectory.resolve("$artifactId/$version")
            // A snapshot's files are named by timestamp (artifact-1.0-20260101.120000-1.jar).
            val base = directory.listFiles()?.map { it.name }?.find { it.endsWith(".pom") }?.removeSuffix(".pom")
                ?: "$artifactId-$version"
            for (suffix in listOf(".jar", "-sources.jar", "-javadoc.jar", ".pom")) {
                val file = directory.resolve("$base$suffix")
                if (!file.isFile) {
                    problems += "missing ${file.relativeTo(staging.get().asFile)}"
                    continue
                }
                for (checksum in listOf("md5", "sha1")) {
                    if (!File("${file.path}.$checksum").isFile) {
                        problems += "missing ${file.name}.$checksum"
                    }
                }
                if (File("${file.path}.asc").isFile) signed++ else unsigned++
            }
            if (artifactId == agentArtifactId.get()) {
                checkNativeLibraries(directory.resolve("$base.jar"), problems)
            }
        }
        when {
            unsigned == 0 -> {}
            requireSignatures.get() -> problems += "$unsigned files aren't signed"
            signed > 0 -> problems += "$signed files are signed and $unsigned aren't"
            else -> logger.warn("Nothing is signed (no signing key configured); the release task requires signatures.")
        }
        if (problems.isNotEmpty()) {
            throw GradleException("The staged release isn't fit to publish:\n  " + problems.joinToString("\n  "))
        }
    }

    private fun checkNativeLibraries(jar: File, problems: MutableList<String>) {
        if (!jar.isFile) return
        val prefix = "META-INF/native-libs/"
        val found = ZipFile(jar).use { zip ->
            zip.entries().asSequence().map { it.name }
                .filter { it.startsWith(prefix) && !it.endsWith("/") }
                .toList()
        }
        // The recording module is bundled into the agent jar, so its users need nothing else on the class path.
        val bundled = ZipFile(jar).use { zip -> zip.getEntry("instructive/recording/Recording.class") != null }
        if (!bundled) {
            problems += "${jar.name} doesn't bundle the recording module's classes"
        }
        val platforms = found.map { it.removePrefix(prefix).substringBefore('/') }.toSet()
        val expected = nativePlatforms.get().toSet()
        for (missing in expected - platforms) {
            problems += "${jar.name} has no native library for $missing (build with " +
                "-Pinstructive.buildNative=false -Pinstructive.nativeLibs=<dir of META-INF/native-libs/...>)"
        }
        for (unexpected in platforms - expected) {
            problems += "${jar.name} has a native library for $unexpected, which isn't released " +
                "(-Pinstructive.buildNative=false leaves out the host's)"
        }
        logger.lifecycle("${jar.name} embeds:\n  " + found.sorted().joinToString("\n  "))
    }
}
