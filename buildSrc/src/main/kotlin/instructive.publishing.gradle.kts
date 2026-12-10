// Publishing for a module released to Maven Central: POM metadata, signing, and a
// "staging" repository (a directory under the root build) that the root project's
// release tasks verify, bundle and upload. A java-library module is published from its
// `java` component with sources and javadoc jars; a module without one (the agent)
// creates its own publication named "maven", and gets the same metadata and signing.
// Only publications named "maven" are released: cpp-library adds its own (headers and
// binaries) to the agent, which are neither configured nor staged.
import instructive.release.Release

plugins {
    `maven-publish`
    signing
}

plugins.withId("java-library") {
    extensions.configure<JavaPluginExtension> {
        withSourcesJar()
        withJavadocJar()
    }
    extensions.configure<PublishingExtension> {
        publications.create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}

tasks.withType<Javadoc>().configureEach {
    // Javadoc here is written for people reading the source; don't fail the build on
    // missing comments and the like.
    (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
}

extensions.configure<PublishingExtension> {
    publications.withType<MavenPublication>().matching { it.name == "maven" }.configureEach {
        artifactId = Release.artifactId(project.name)
        pom {
            name = artifactId
            description = provider { project.description ?: error("${project.path} has no description") }
            url = Release.URL
            licenses {
                license {
                    name = "Apache License, Version 2.0"
                    url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                    distribution = "repo"
                }
            }
            developers {
                developer {
                    id = "richardstartin"
                    name = "Richard Startin"
                    url = "https://github.com/richardstartin"
                }
            }
            scm {
                url = Release.URL
                connection = "scm:git:${Release.URL}.git"
                developerConnection = "scm:git:ssh://git@github.com/richardstartin/instructive.git"
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir(Release.STAGING_DIRECTORY))
        }
    }
}

// Each staging starts from an empty directory, so a bundle never holds an earlier
// version's files.
tasks.withType<PublishToMavenRepository>().configureEach {
    if (name.endsWith("ToStagingRepository")) {
        dependsOn(":cleanReleaseStaging")
    }
}

// Signing keys, in order: an ASCII-armoured key in SIGNING_KEY (with SIGNING_PASSWORD,
// and SIGNING_KEY_ID for a subkey) or the Gradle properties signingKey/signingPassword
// (/signingKeyId), as CI provides them; the gpg command with -Pinstructive.signing.gpg=true
// (and signing.gnupg.keyName); otherwise Gradle's signing.keyId/password/secretKeyRingFile.
// Signing is required by the release task; without a key anything else stages unsigned.
// An empty variable counts as unset: GitHub Actions passes a secret that isn't defined
// (an optional SIGNING_KEY_ID) as an empty string.
fun setting(variable: String, property: String) =
    providers.environmentVariable(variable).filter(String::isNotBlank)
        .orElse(providers.gradleProperty(property).filter(String::isNotBlank))
val signingKey = setting("SIGNING_KEY", "signingKey")
val signingPassword = setting("SIGNING_PASSWORD", "signingPassword")
val signingKeyId = setting("SIGNING_KEY_ID", "signingKeyId")

extensions.configure<SigningExtension> {
    when {
        signingKey.isPresent ->
            if (signingKeyId.isPresent) {
                useInMemoryPgpKeys(signingKeyId.get(), signingKey.get(), signingPassword.getOrElse(""))
            } else {
                useInMemoryPgpKeys(signingKey.get(), signingPassword.getOrElse(""))
            }
        providers.gradleProperty("instructive.signing.gpg").map(String::toBoolean).getOrElse(false) -> useGpgCmd()
    }
    setRequired({ gradle.taskGraph.hasTask(":release") })
    sign(extensions.getByType<PublishingExtension>().publications.matching { it.name == "maven" })
}
