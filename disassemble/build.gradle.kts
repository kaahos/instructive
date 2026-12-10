plugins {
    `java-library`
    id("instructive.publishing")
}

description = "AArch64 and x86-64 disassemblers, matching llvm-objdump, with register usage models."

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
