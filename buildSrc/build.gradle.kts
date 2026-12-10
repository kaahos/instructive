// Build logic shared by the published modules (the `instructive.publishing` convention
// plugin) and the release tasks the root project registers (instructive.release).
plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
}
