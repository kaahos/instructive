import instructive.release.Release
import instructive.release.UploadToCentral
import instructive.release.VerifyStaging
import java.time.Duration

subprojects {
    // Maven Central requires a namespace verified as the publisher's.
    group = "io.github.richardstartin"
    // A release sets the version: ./gradlew release -Pinstructive.version=1.0.0
    version = providers.gradleProperty("instructive.version").getOrElse("0.1.0-SNAPSHOT")

    repositories {
        mavenCentral()
    }

    // Everything compiles for Java 17, the oldest supported runtime, with whichever JDK
    // runs Gradle (17 or newer), so the same build tests on JDK 17, 21 and 25.
    tasks.withType<JavaCompile>().configureEach {
        options.release = 17
    }

    // Every jar carries the licence.
    tasks.withType<Jar>().configureEach {
        from(rootProject.file("LICENSE")) {
            into("META-INF")
        }
    }
}

// Releasing to Maven Central (see README, "Releasing"):
//
//   ./gradlew releaseDryRun -Pinstructive.version=1.0.0 -Pinstructive.buildNative=false \
//       -Pinstructive.nativeLibs=<dir>
//   ./gradlew release       -Pinstructive.version=1.0.0 -Pinstructive.buildNative=false \
//       -Pinstructive.nativeLibs=<dir>
//
// Both stage the published modules (Release.PROJECTS) signed into build/release/staging,
// verify them and zip them into a bundle for the Central Portal; only `release` uploads it.
// The dry run tolerates a snapshot version and a missing signing key, with a warning, and
// -Pinstructive.release.nativePlatforms=<os-arch,...> may name other native libraries for
// the agent jar (e.g. macos-aarch64, to try it on a Mac); the release insists on
// Release.NATIVE_PLATFORMS, which come from builds on other machines (CI's matrix).
val stagingDirectory = layout.buildDirectory.dir(Release.STAGING_DIRECTORY)
val releasing = providers.provider { gradle.taskGraph.hasTask(":release") }
val requestedNativePlatforms = providers.gradleProperty("instructive.release.nativePlatforms")
    .map { value -> value.split(',').map(String::trim).filter(String::isNotEmpty) }

val cleanReleaseStaging = tasks.register<Delete>("cleanReleaseStaging") {
    delete(stagingDirectory)
}

val stageRelease = tasks.register("stageRelease") {
    group = "publishing"
    description = "Publishes the released modules, signed when a key is configured, to build/release/staging."
    dependsOn(Release.PROJECTS.map { "$it:publishMavenPublicationToStagingRepository" })
}

val verifyRelease = tasks.register<VerifyStaging>("verifyRelease") {
    group = "publishing"
    description = "Checks the staged release has everything Maven Central requires."
    dependsOn(stageRelease)
    this.staging = stagingDirectory
    groupId = provider { project(":agent").group.toString() }
    version = provider { project(":agent").version.toString() }
    artifactIds = Release.PROJECTS.map { Release.artifactId(project(it).name) }
    agentArtifactId = Release.artifactId("agent")
    nativePlatforms = releasing.flatMap { release ->
        if (release) providers.provider { Release.NATIVE_PLATFORMS }
        else requestedNativePlatforms.orElse(Release.NATIVE_PLATFORMS)
    }
    requireSignatures = releasing
    allowSnapshot = releasing.map { !it }
}

val releaseBundle = tasks.register<Zip>("releaseBundle") {
    group = "publishing"
    description = "Zips the staged release into a bundle for the Maven Central Portal."
    dependsOn(verifyRelease)
    from(stagingDirectory)
    // The Portal builds the repository's metadata itself.
    exclude("**/maven-metadata.xml*")
    destinationDirectory = layout.buildDirectory.dir("release")
    archiveFileName = provider { "instructive-${project(":agent").version}-bundle.zip" }
}

gradle.taskGraph.whenReady {
    if (hasTask(":release") && requestedNativePlatforms.isPresent) {
        throw GradleException("-Pinstructive.release.nativePlatforms is for releaseDryRun only")
    }
}

tasks.register("releaseDryRun") {
    group = "publishing"
    description = "Stages, verifies and bundles a release for Maven Central without uploading it."
    dependsOn(releaseBundle)
    val bundle = releaseBundle.flatMap { it.archiveFile }
    doLast {
        val file = bundle.get().asFile
        val entries = java.util.zip.ZipFile(file).use { zip -> zip.entries().asSequence().map { it.name }.filter { !it.endsWith("/") }.sorted().toList() }
        logger.lifecycle("Dry run: ${file.relativeTo(rootDir)} (${file.length() / 1024} KiB), not uploaded:\n  " + entries.joinToString("\n  "))
    }
}

tasks.register<UploadToCentral>("release") {
    group = "publishing"
    description = "Stages, verifies, bundles and uploads a release to Maven Central."
    bundle = releaseBundle.flatMap { it.archiveFile }
    deploymentName = provider { "instructive ${project(":agent").version}" }
    // USER_MANAGED leaves the validated deployment to be published from the Portal's UI.
    publishingType = providers.gradleProperty("instructive.release.publishingType").orElse("USER_MANAGED")
    username = providers.environmentVariable("MAVEN_CENTRAL_USERNAME").orElse(providers.gradleProperty("mavenCentralUsername"))
    password = providers.environmentVariable("MAVEN_CENTRAL_PASSWORD").orElse(providers.gradleProperty("mavenCentralPassword"))
    validationTimeout = Duration.ofMinutes(30)
}
