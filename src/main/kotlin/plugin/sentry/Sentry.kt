package moe.bitt.plugin.sentry

import io.ktor.client.plugins.logging.LogLevel
import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
import moe.bitt.getKtorLogLevel


fun Application.configureSentry(config: ApplicationConfig, isDevelopment: Boolean = true) {
    val dsn = config.propertyOrNull("sentry.dsn")?.getString()?.takeIf { it.isNotBlank() }
    if (dsn == null) {
        log.info("Sentry DSN is not configured; Sentry monitoring is disabled.")
        return
    }

    install(SentryFeature) {
        setDSN(dsn = dsn)
        setIsDevelopment(
            isDevelopment = getKtorLogLevel() == LogLevel.ALL
        )
    }
}
