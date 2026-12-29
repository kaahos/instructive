// The command-line tool: bin/instructive (Python 3), which attaches the agent to a
// running JVM through HotSpot's attach mechanism without starting a JVM itself, and runs
// the analysis (instructive.analyse.report.Main) on what it records. `dist` lays it out
// as build/instructive/{bin,lib} with the LICENSE, the jars under fixed names the script expects.
plugins {
    base
}

// Just the agent jar: everything it needs at run time is inside it.
val agent = configurations.create("agent") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

// The analysis and what it reads recordings and decodes code with.
val analysis = configurations.create("analysis") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    agent(project(path = ":agent", configuration = "agentJar"))
    analysis(project(":analyse"))
    analysis(project(":disassemble"))
    analysis(project(":recording"))
}

// The analysis as a native executable, lib/instructive-analyse, built by GraalVM's native-image
// from the analysis jars: a short-lived JVM spends most of its CPU on JIT compilation (C2
// compiled the rules' and the schedule's largest methods over and over), which ahead-of-time
// compiled code doesn't. Needs a GraalVM for JDK 25+, from -Pinstructive.graalvmHome or
// $GRAALVM_HOME (docker/fetch-graalvm.sh downloads the one CI uses); `dist` includes it with
// -Pinstructive.nativeImage=true. native-image only builds for the host, so CI builds one per
// platform (nativeImagePlatform) in the agent's test jobs and packs each into a tarball of
// its own (platformDistTars). bin/instructive runs it when it is there and can run.
val graalvmHome = providers.gradleProperty("instructive.graalvmHome")
    .orElse(providers.environmentVariable("GRAALVM_HOME"))
// The CPU the image may assume: compatibility (x86-64-v1, armv8-a) by default, so a release
// runs on any CPU of its architecture; native-image's own default is x86-64-v3 (AVX2) and
// armv8.1-a, which an old Xeon, Rosetta before macOS 15 or a Cortex-A72 would refuse.
val nativeImageMarch = providers.gradleProperty("instructive.nativeImage.march").orElse("compatibility")

// The host's platform, named as the agent's native libraries are, except that one Linux
// image serves glibc and musl alike (see nativeImageLinkage).
fun nativeImagePlatform(): String {
    val os = System.getProperty("os.name").lowercase()
    val osName = when {
        os.startsWith("linux") -> "linux"
        os.startsWith("mac") -> "macos"
        else -> throw GradleException("no native image for ${System.getProperty("os.name")}")
    }
    val arch = when (System.getProperty("os.arch").lowercase()) {
        "x86_64", "amd64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> throw GradleException("no native image for ${System.getProperty("os.arch")}")
    }
    return "$osName-$arch"
}

// How the image links on each platform. Linux x86-64: fully static against musl
// (docker/linux-build.Dockerfile's native-image stage has the toolchain), so one executable
// runs on any distribution, glibc or musl. Linux AArch64: GraalVM supports musl only on
// AMD64 and refuses --static without it, so everything is static but libc, which is
// glibc 2.35's (Ubuntu 22.04) or newer; on musl the executable can't start and
// bin/instructive uses the JVM. macOS: built for macOS 11, as the agent's library is
// (agent/build.gradle.kts), else the linker stamps the build machine's version (15 on CI)
// as the minimum and older ones refuse it (MACOSX_DEPLOYMENT_TARGET doesn't reach it).
fun nativeImageLinkage(platform: String): List<String> = when (platform) {
    "linux-x86_64" -> listOf("--static", "--libc=musl")
    "linux-aarch64" -> listOf("--static-nolibc")
    else -> listOf("-H:NativeLinkerOption=-mmacosx-version-min=11.0")
}

val nativeImageOutput = layout.buildDirectory.file("native/instructive-analyse")
val nativeImage = tasks.register<Exec>("nativeImage") {
    description = "Compiles the analysis into a native executable with GraalVM native-image."
    val metadata = file("src/native-image")
    inputs.files(analysis)
    inputs.dir(metadata)
    inputs.property("graalvmHome", graalvmHome.orElse(""))
    inputs.property("march", nativeImageMarch)
    outputs.file(nativeImageOutput)
    doFirst {
        val home = graalvmHome.orNull
            ?: throw GradleException("nativeImage needs GraalVM: set -Pinstructive.graalvmHome=<dir> or GRAALVM_HOME")
        val tool = File(home, "bin/native-image")
        if (!tool.canExecute()) {
            throw GradleException("no native-image in $home/bin")
        }
        executable = tool.path
        val out = nativeImageOutput.get().asFile
        out.parentFile.mkdirs()
        args(
            "-cp", analysis.files.joinToString(File.pathSeparator),
            // The cost tables and x86 opcode table are resources; reachability-metadata.json lists them.
            "-H:ConfigurationFileDirectories=${metadata.path}",
            // Measured on an M2 (hotspots --top 1000, 504 methods): 10.8 s at the default -O2,
            // 8.9 s at -O3; -march=native gave nothing over the default.
            "-O3",
            "-march=${nativeImageMarch.get()}",
            // The serial GC's young generation is about 48 MB by default: 315 collections, 2.4 s
            // of the 10.8. A 512 MB minimum heap with a 256 MB young generation (defaults the
            // command line can override) took it to 7.4 s, peaking at 255 MB resident (the JVM: 655).
            "-R:MinHeapSize=512m",
            "-R:MaxNewSize=256m",
        )
        args(nativeImageLinkage(nativeImagePlatform()))
        args("-o", out.path, "instructive.analyse.report.Main")
    }
}

val includeNativeImage = providers.gradleProperty("instructive.nativeImage").map { it.toBoolean() }.orElse(false)

val dist = tasks.register<Sync>("dist") {
    description = "Lays out the command-line tool in build/instructive."
    into(layout.buildDirectory.dir("instructive"))
    from(rootProject.file("LICENSE"))
    from("bin") {
        into("bin")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(agent) {
        into("lib")
        rename { "agent.jar" }
    }
    from(analysis) {
        into("lib")
        rename("(analyse|disassemble|recording)-.*\\.jar", "$1.jar")
    }
    if (includeNativeImage.get()) {
        from(nativeImage) {
            into("lib")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}

// The same layout as a tarball for a release, instructive-<version>/ inside, so the tool
// can be unpacked anywhere and run (bin/instructive stays executable, unlike in a zip).
val distTar = tasks.register<Tar>("distTar") {
    description = "Packs the command-line tool into build/distributions/instructive-<version>.tar.gz."
    group = "distribution"
    compression = Compression.GZIP
    archiveFileName = provider { "instructive-${project.version}.tar.gz" }
    destinationDirectory = layout.buildDirectory.dir("distributions")
    into(provider { "instructive-${project.version}" })
    from(dist) {
        exclude("bin/**")
    }
    from(dist.map { it.destinationDir.resolve("bin") }) {
        into("bin")
        filePermissions { unix("rwxr-xr-x") }
    }
}

// A tarball per platform, instructive-<version>-<platform>.tar.gz, each the distTar's
// layout with that platform's native image as lib/instructive-analyse: the images built by
// CI's jobs, from -Pinstructive.nativeImages=<dir>, which holds <platform>/instructive-analyse
// for each platform to pack (linux-x86_64, linux-aarch64, macos-x86_64, macos-aarch64).
val platformDistTars = tasks.register("platformDistTars") {
    description = "Packs the command-line tool with each platform's native image from -Pinstructive.nativeImages."
    group = "distribution"
}
providers.gradleProperty("instructive.nativeImages").orNull?.let { path ->
    val images = file(path)
    val platforms = images.listFiles { f -> File(f, "instructive-analyse").isFile }?.map { it.name }?.sorted().orEmpty()
    if (platforms.isEmpty()) {
        throw GradleException("no <platform>/instructive-analyse in $images")
    }
    for (platform in platforms) {
        val tar = tasks.register<Tar>("distTar-$platform") {
            description = "Packs the command-line tool with the $platform native image."
            group = "distribution"
            compression = Compression.GZIP
            archiveFileName = provider { "instructive-${project.version}-$platform.tar.gz" }
            destinationDirectory = layout.buildDirectory.dir("distributions")
            into(provider { "instructive-${project.version}" })
            from(dist) {
                exclude("bin/**", "lib/instructive-analyse")
            }
            from(dist.map { it.destinationDir.resolve("bin") }) {
                into("bin")
                filePermissions { unix("rwxr-xr-x") }
            }
            from(File(images, "$platform/instructive-analyse")) {
                into("lib")
                filePermissions { unix("rwxr-xr-x") }
            }
        }
        platformDistTars.configure { dependsOn(tar) }
    }
}

tasks.named("assemble") {
    dependsOn(dist)
}
