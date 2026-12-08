import org.apache.tools.ant.filters.ReplaceTokens

plugins {
    kotlin("jvm") version "2.2.21"
    alias(libs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sentry)
}

group = "moe.bitt.reels.api"
version = "0.1.2"

application {
    mainClass = "moe.bitt.ApplicationKt"
}

repositories {
    google()
    mavenCentral()
    maven("https://gitlab.com/api/v4/projects/69984153/packages/maven")
}

dependencies {
    implementation(project(":proxy-api"))
    implementation("io.ktor:ktor-server-default-headers")
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.openapi)
    implementation(libs.ktor.server.swagger)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.exposed.core)
    implementation(libs.exposed.dao)
    implementation(libs.exposed.json)
    implementation(libs.exposed.jdbc)
    implementation(libs.flyway.core)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)

    implementation(libs.sentry)
    implementation(libs.sentry.okhttp)
    configurations.configureEach {
        exclude(group = "io.sentry", module = "sentry-android-okhttp")
    }

    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.micrometer.registry.prometheus)

    implementation(libs.exposed.kotlin.datetime)

    implementation(libs.koin.ktor)
    implementation(libs.koin.logger.slf4j)
    implementation(libs.logback.classic)
    implementation(libs.ktor.server.config.yaml)
    implementation("io.bitnik212:reels-downloader:0.1.1")
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.logging)

    implementation("software.amazon.awssdk:s3:2.25.50")
    implementation("software.amazon.awssdk:netty-nio-client:2.25.50")

    // чтобы использовать SdkPublisher удобнее
    implementation("io.projectreactor:reactor-core:3.6.3")

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit)
}

kotlin {
    jvmToolchain(17)
}

tasks.withType<JavaCompile> {
    options.release.set(17)
}

val sentryAuthToken = System.getenv("SENTRY_AUTH_TOKEN")?.takeIf { it.isNotBlank() }

sentry {
    // Generates a JVM (Java, Kotlin, etc.) source bundle and uploads your source code to Sentry.
    // This enables source context, allowing you to see your source
    // code as part of your stack traces in Sentry.
    includeSourceContext = sentryAuthToken != null
    autoUploadSourceContext = sentryAuthToken != null

    org = "sentry"
    projectName = "reels-api"
    authToken = sentryAuthToken
}


tasks.processResources {
    inputs.property("version", project.version.toString())

    filesMatching("openapi/documentation.yaml") {
        filter<ReplaceTokens>(
            "tokens" to mapOf(
                "version" to project.version.toString()
            )
        )
    }
}
