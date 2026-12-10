package instructive.release

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.time.Duration
import java.util.Base64
import java.util.UUID

/**
 * Uploads a bundle to the Maven Central Portal's publisher API and waits until the
 * deployment is validated (`USER_MANAGED`: then published from the Portal's UI) or
 * published (`AUTOMATIC`), failing if validation fails.
 */
@DisableCachingByDefault(because = "Publishes to a remote service")
abstract class UploadToCentral : DefaultTask() {
    @get:InputFile
    abstract val bundle: RegularFileProperty

    @get:Input
    abstract val deploymentName: Property<String>

    /** `USER_MANAGED` or `AUTOMATIC`. */
    @get:Input
    abstract val publishingType: Property<String>

    /** A Portal user token's name and password. */
    @get:Internal
    abstract val username: Property<String>

    @get:Internal
    abstract val password: Property<String>

    @get:Internal
    abstract val validationTimeout: Property<Duration>

    @TaskAction
    fun upload() {
        val type = publishingType.get()
        if (type != "USER_MANAGED" && type != "AUTOMATIC") {
            throw GradleException("publishing type must be USER_MANAGED or AUTOMATIC, not $type")
        }
        if (!username.isPresent || !password.isPresent) {
            throw GradleException(
                "No Maven Central credentials: set MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD " +
                    "(a Portal user token), or the Gradle properties mavenCentralUsername and mavenCentralPassword."
            )
        }
        val authorization = "Bearer " + Base64.getEncoder()
            .encodeToString("${username.get()}:${password.get()}".toByteArray(UTF_8))
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()

        val file = bundle.get().asFile.toPath()
        val boundary = "----instructive-" + UUID.randomUUID()
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"${file.fileName}\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n"
        val body = head.toByteArray(UTF_8) + Files.readAllBytes(file) + "\r\n--$boundary--\r\n".toByteArray(UTF_8)
        val query = "name=" + URLEncoder.encode(deploymentName.get(), UTF_8) + "&publishingType=$type"
        logger.lifecycle("Uploading ${file.fileName} to Maven Central ($type)")
        val upload = client.send(
            HttpRequest.newBuilder(URI("$API/upload?$query"))
                .header("Authorization", authorization)
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .timeout(Duration.ofMinutes(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (upload.statusCode() !in 200..299) {
            throw GradleException("Upload failed with HTTP ${upload.statusCode()}: ${upload.body()}")
        }
        val id = upload.body().trim()
        logger.lifecycle("Deployment $id: https://central.sonatype.com/publishing/deployments")

        val done = if (type == "AUTOMATIC") "PUBLISHED" else "VALIDATED"
        val deadline = System.nanoTime() + validationTimeout.get().toNanos()
        var last = ""
        while (true) {
            val status = client.send(
                HttpRequest.newBuilder(URI("$API/status?id=" + URLEncoder.encode(id, UTF_8)))
                    .header("Authorization", authorization)
                    .timeout(Duration.ofMinutes(1))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (status.statusCode() !in 200..299) {
                throw GradleException("Status of deployment $id failed with HTTP ${status.statusCode()}: ${status.body()}")
            }
            val state = STATE.find(status.body())?.groupValues?.get(1) ?: "UNKNOWN"
            if (state != last) {
                logger.lifecycle("Deployment $id: $state")
                last = state
            }
            when {
                state == done -> break
                state == "FAILED" -> throw GradleException("Deployment $id failed:\n${status.body()}")
                System.nanoTime() > deadline ->
                    throw GradleException("Deployment $id still $state after ${validationTimeout.get()}; see the Portal")
            }
            Thread.sleep(10_000)
        }
        if (type == "USER_MANAGED") {
            logger.lifecycle("Validated: publish (or drop) deployment $id at https://central.sonatype.com/publishing/deployments")
        }
    }

    private companion object {
        const val API = "https://central.sonatype.com/api/v1/publisher"
        val STATE = Regex("\"deploymentState\"\\s*:\\s*\"([A-Z_]+)\"")
    }
}
