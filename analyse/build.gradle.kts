plugins {
    `java-library`
    id("instructive.publishing")
    id("me.champeau.jmh") version "0.7.3"
}

description = "Analysis of sampled JIT-compiled machine code: control flow, dependencies and rules that explain hot code."

dependencies {
    // Analysis works on decoded instructions, so disassemble's types are part of this API.
    api(project(":disassemble"))
    // The report (instructive.analyse.report) reads recordings, and exposes them.
    api(project(":recording"))

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// The benchmarks run the rules on the recorded listings the tests use.
sourceSets.named("jmh") {
    resources.srcDir("src/test/resources")
}

jmh {
    jmhVersion = "1.37"
    includeTests = false
    // e.g. ./gradlew :analyse:jmh -Pjmh.includes=PointerChasing
    providers.gradleProperty("jmh.includes").orNull?.let { includes = listOf(it) }
}
