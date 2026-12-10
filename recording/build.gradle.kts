plugins {
    `java-library`
    id("instructive.publishing")
}

description = "The instructive recording format: reads and writes recordings of sampled JIT-compiled code."

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
