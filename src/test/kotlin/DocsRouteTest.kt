package moe.bitt

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocsRouteTest {

    @Test
    fun `GET docs and docs slash serve Swagger UI pointing to documentation yaml`() = testApplication {
        application {
            configureHTTP()
        }

        listOf("/docs", "/docs/").forEach { path ->
            val response = client.get(path)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("Ktor", response.headers["X-Engine"])
            assertEquals(ContentType.Text.Html.withoutParameters(), response.contentType()?.withoutParameters())

            val body = response.bodyAsText()
            assertTrue(body.contains("swagger-ui"), "Expected swagger-ui container in $path response")
            assertTrue(body.contains("SwaggerUIBundle"), "Expected SwaggerUIBundle script in $path response")
            assertTrue(body.contains("/docs/documentation.yaml"), "Expected OpenAPI YAML URL in $path response")
        }
    }

    @Test
    fun `GET docs documentation yaml serves processed OpenAPI specification`() = testApplication {
        application {
            configureHTTP()
        }

        val response = client.get("/docs/documentation.yaml")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Ktor", response.headers["X-Engine"])
        assertEquals("application/yaml", response.contentType()?.withoutParameters()?.toString())

        val body = response.bodyAsText()
        assertTrue(body.contains("openapi:"), "Expected OpenAPI header in YAML")
        assertTrue(body.contains("/reels/{reel_id}"), "Expected /reels/{reel_id} route in YAML")
    }
}
