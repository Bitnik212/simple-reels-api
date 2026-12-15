package moe.bitt

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.*

private const val OPENAPI_SPEC_RESOURCE = "openapi/documentation.yaml"

private object OpenApiResourceAnchor

private val SWAGGER_UI_HTML = """
    <!DOCTYPE html>
    <html lang="en">
    <head>
        <meta charset="UTF-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <title>Swagger UI</title>
        <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@5/swagger-ui.css">
    </head>
    <body>
        <div id="swagger-ui"></div>
        <script src="https://unpkg.com/swagger-ui-dist@5/swagger-ui-bundle.js"></script>
        <script src="https://unpkg.com/swagger-ui-dist@5/swagger-ui-standalone-preset.js"></script>
        <script>
            window.onload = function () {
                window.ui = SwaggerUIBundle({
                    url: "/docs/documentation.yaml",
                    dom_id: "#swagger-ui",
                    presets: [
                        SwaggerUIBundle.presets.apis,
                        SwaggerUIStandalonePreset
                    ],
                    layout: "StandaloneLayout"
                });
            };
        </script>
    </body>
    </html>
""".trimIndent()

private suspend fun ApplicationCall.respondSwaggerUi() {
    respondText(SWAGGER_UI_HTML, ContentType.Text.Html)
}

fun Application.configureHTTP() {
    install(DefaultHeaders) {
        header("X-Engine", "Ktor") // will send this header with each response
    }
    routing {
        get("/docs") {
            call.respondSwaggerUi()
        }
        get("/docs/") {
            call.respondSwaggerUi()
        }
        get("/docs/documentation.yaml") {
            val yaml = OpenApiResourceAnchor::class.java.classLoader
                .getResourceAsStream(OPENAPI_SPEC_RESOURCE)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
            if (yaml == null) {
                call.respond(HttpStatusCode.NotFound, "OpenAPI specification not found")
            } else {
                call.respondText(yaml, ContentType.parse("application/yaml"))
            }
        }
    }
}
