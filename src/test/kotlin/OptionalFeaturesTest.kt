package moe.bitt

import io.ktor.server.application.install
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.sentry.Sentry
import moe.bitt.plugin.sentry.configureSentry
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OptionalFeaturesTest {

    @AfterTest
    fun tearDown() {
        Sentry.close()
    }

    @Test
    fun `application yaml loads without proxyline and sentry environment variables`() {
        val requiredProps = mapOf(
            "DB_USER" to "postgres",
            "DB_PASSWORD" to "postgres",
            "DB_URL" to "jdbc:postgresql://localhost:5432/postgres",
            "S3_BUCKET" to "test-bucket",
            "S3_ENDPOINT_URL" to "https://example.com",
            "S3_ACCESS_KEY" to "test-access",
            "S3_SECRET_KEY" to "test-secret"
        )
        val previous = requiredProps.keys.associateWith { System.getProperty(it) }
        try {
            requiredProps.forEach { (k, v) -> System.setProperty(k, v) }

            val config = ApplicationConfig("application.yaml")

            if (System.getenv("S3_REGION") == null) {
                assertEquals("ru-central1", config.property("s3.region").getString())
            }
            if (System.getenv("PROXYLINE_API_KEY") == null) {
                assertNull(config.propertyOrNull("proxyline.api-key"))
            }
            if (System.getenv("PROXYLINE_API_HOSTNAME") == null) {
                assertEquals("panel.proxyline.net", config.property("proxyline.hostname").getString())
            }
            if (System.getenv("PROXYLINE_TAG") == null) {
                assertEquals("myreels", config.property("proxyline.tag").getString())
            }
            if (System.getenv("SENTRY_DSN") == null) {
                assertNull(config.propertyOrNull("sentry.dsn"))
            }
            if (System.getenv("SENTRY_AUTH_TOKEN") == null) {
                assertNull(config.propertyOrNull("sentry.auth_token"))
            }
        } finally {
            previous.forEach { (k, v) ->
                if (v == null) System.clearProperty(k) else System.setProperty(k, v)
            }
        }
    }

    @Test
    fun `application yaml resolves proxyline and sentry properties when provided`() {
        val props = mapOf(
            "DB_USER" to "postgres",
            "DB_PASSWORD" to "postgres",
            "DB_URL" to "jdbc:postgresql://localhost:5432/postgres",
            "S3_BUCKET" to "test-bucket",
            "S3_ENDPOINT_URL" to "https://example.com",
            "S3_ACCESS_KEY" to "test-access",
            "S3_SECRET_KEY" to "test-secret",
            "PROXYLINE_API_KEY" to "test-proxy-key",
            "SENTRY_DSN" to "https://public@example.ingest.sentry.io/123456"
        )
        val previous = props.keys.associateWith { System.getProperty(it) }
        try {
            props.forEach { (k, v) -> System.setProperty(k, v) }

            val config = ApplicationConfig("application.yaml")

            assertEquals("test-proxy-key", config.propertyOrNull("proxyline.api-key")?.getString())
            assertEquals("https://public@example.ingest.sentry.io/123456", config.propertyOrNull("sentry.dsn")?.getString())
        } finally {
            previous.forEach { (k, v) ->
                if (v == null) System.clearProperty(k) else System.setProperty(k, v)
            }
        }
    }

    @Test
    fun `configureSentry skips initialization when dsn is missing or blank`() = testApplication {
        application {
            configureSentry(MapApplicationConfig())
            assertFalse(Sentry.isEnabled())

            configureSentry(MapApplicationConfig("sentry.dsn" to "   "))
            assertFalse(Sentry.isEnabled())
        }
    }

    @Test
    fun `configureSentry initializes sentry when dsn is provided`() = testApplication {
        application {
            val config = MapApplicationConfig(
                "sentry.dsn" to "https://public@example.ingest.sentry.io/123456"
            )
            configureSentry(config)
            assertTrue(Sentry.isEnabled())
        }
    }

    @Test
    fun `configureRouting works without proxyline api key`() = testApplication {
        application {
            val config = MapApplicationConfig()
            install(Koin) {
                modules(module {
                    single<ApplicationConfig> { config }
                })
            }
            configureRouting()
        }
    }
}
