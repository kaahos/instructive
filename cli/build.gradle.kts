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
