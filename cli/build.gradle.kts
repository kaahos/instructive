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
// $GRAALVM_HOME; `dist` includes it with -Pinstructive.nativeImage=true. It is built for
// the host's OS and architecture only. bin/instructive runs it when it is there.
val graalvmHome = providers.gradleProperty("instructive.graalvmHome")
    .orElse(providers.environmentVariable("GRAALVM_HOME"))
val nativeImageOutput = layout.buildDirectory.file("native/instructive-analyse")
val nativeImage = tasks.register<Exec>("nativeImage") {
    description = "Compiles the analysis into a native executable with GraalVM native-image."
    val metadata = file("src/native-image")
    inputs.files(analysis)
    inputs.dir(metadata)
    inputs.property("graalvmHome", graalvmHome.orElse(""))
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
            // 8.9 s at -O3; -march=native gave nothing, so the image runs on any CPU of its arch.
            "-O3",
            // The serial GC's young generation is about 48 MB by default: 315 collections, 2.4 s
            // of the 10.8. A 512 MB minimum heap with a 256 MB young generation (defaults the
            // command line can override) took it to 7.4 s, peaking at 255 MB resident (the JVM: 655).
            "-R:MinHeapSize=512m",
            "-R:MaxNewSize=256m",
            "-o", out.path,
            "instructive.analyse.report.Main",
        )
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

tasks.named("assemble") {
    dependsOn(dist)
}
