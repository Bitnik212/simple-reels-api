# 🎬 Simple Reels API

A high-performance, asynchronous Ktor-based microservice for fetching Instagram Reels metadata and downloading videos to S3-compatible storage, featuring PostgreSQL caching, automatic Flyway migrations, expired CDN signature recovery, bulk & caption-search endpoints, and optional ProxyLine proxy rotation and Sentry error tracking.

[![Ktor](https://img.shields.io/badge/Ktor-3.3.x-blueviolet?style=for-the-badge&logo=ktor)](https://ktor.io/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.x-blue?style=for-the-badge&logo=kotlin)](https://kotlinlang.org/)
[![Java](https://img.shields.io/badge/Java-17-orange?style=for-the-badge&logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=for-the-badge)](./LICENSE)

---

## ✨ Features

- **🚀 Ktor Powered**: Fully asynchronous Ktor 3 + Netty microservice (`moe.bitt.ApplicationKt`).
- **🗄️ PostgreSQL Caching & Automatic Migrations**: Caches Reel `ShortcodeMedia` metadata (`JSONB`) and uploaded S3 video URLs in PostgreSQL via Exposed ORM + HikariCP, with automatic Flyway migrations (`V1`, `V2`) on startup.
- **🔑 Media ID Deduplication**: Uses Instagram's canonical numeric media ID (`pk`, falling back to normalized `id` / shortcode) as the unique key in PostgreSQL (`media_id`) and S3 (`video/{media_id}.mp4`), while accepting either shortcode or cached media ID in requests.
- **📦 S3 Video Storage & Expired Signature Recovery**: Downloads Reels and uploads MP4 streams to any S3-compatible storage (with path-style addressing enabled). On `POST /reels/{reel_id}`, probes any cached `video_url` with a bounded `Range: bytes=0-1023` request and automatically performs a full metadata refresh and re-download when a CDN URL signature expires (`URL signature expired`) or the cached video is unreachable/invalid.
- **🔍 Single, Bulk & Search Metadata Endpoints**: Fetch single Reel metadata, fetch multiple Reels concurrently in bulk, and search cached Reels by caption text or shortcodes/media IDs.
- **🔄 Optional Proxy Rotation**: Integrates with [ProxyLine](https://proxyline.net/) via the internal `:proxy-api` module for round-robin HTTP proxy rotation (disabled automatically if `PROXYLINE_API_KEY` is unset).
- **🛡️ Optional Sentry Error Tracking**: Runtime exception and performance monitoring via `SENTRY_DSN` and optional build-time source context upload via `SENTRY_AUTH_TOKEN` (disabled automatically if unset).
- **📄 OpenAPI / Swagger UI & Request Tracing**: Interactive API documentation at `/docs`, OpenAPI YAML at `/docs/documentation.yaml` (version dynamically injected from Gradle `0.1.2`), and `X-Request-Id` call correlation via Ktor `CallId` + `CallLogging`.

---

## 🛠️ Tech Stack

- **Language / Runtime**: Kotlin 2.2 (JVM 17)
- **Server Framework**: [Ktor](https://ktor.io/) 3.3 (Netty engine)
- **HTTP Client**: [Ktor Client](https://ktor.io/docs/client.html) (OkHttp engine for Instagram fetching and URL probing; CIO engine in `:proxy-api`)
- **Reels Fetching**: `io.bitnik212:reels-downloader:0.1.2`
- **DI**: [Koin](https://insert-koin.io/) (`koin-ktor`)
- **Serialization**: [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (JSON)
- **Database & Migrations**: PostgreSQL, [Exposed](https://github.com/JetBrains/Exposed) ORM (DAO, JSONB, `kotlinx-datetime`), HikariCP, [Flyway](https://flywaydb.org/)
- **Object Storage**: AWS SDK v2 for S3
- **Observability**: [Sentry](https://sentry.io/) SDK & Gradle plugin (optional), Ktor `CallId` & `CallLogging`, Logback
- **API Documentation**: Ktor OpenAPI & Swagger UI

---

## 📁 Project Structure

- **Root module (`src/`)**: Ktor server setup (`Application.kt`, `Routing.kt`, `HTTP.kt`, `Monitoring.kt`, `di.kt`), Exposed/Flyway persistence (`reels/api/db/`, `reels/api/repository/`, `src/main/resources/db/migration/`), S3 client (`reels/api/S3Client.kt`), Reel fetching/download/recovery services (`reels/api/service/ReelService.kt`, `ReelPostVideoResolver.kt`, `ReelMediaId.kt`), and OpenAPI spec (`src/main/resources/openapi/documentation.yaml`).
- **`:proxy-api` module (`proxy-api/`)**: Standalone ProxyLine HTTP API client (`ProxyLineClient`) and tag-filtering proxy lookup service (`ProxyLineService`).

---

## 🚀 Getting Started

### Prerequisites

- JDK 17+
- PostgreSQL database
- S3-compatible storage (e.g., AWS S3, MinIO, Yandex Object Storage)
- Docker (optional, for containerized deployment)
- ProxyLine API key (optional, for HTTP proxy rotation)
- Sentry DSN (optional, for error tracking)

### Configuration

The service is configured via environment variables referenced in `src/main/resources/application.yaml`, `src/main/resources/logback.xml`, `src/main/kotlin/utils.kt`, and `build.gradle.kts`:

| Variable | Description | Default |
|----------|-------------|---------|
| `DB_URL` | JDBC PostgreSQL connection URL (e.g., `jdbc:postgresql://localhost:5432/postgres`) | **Required** |
| `DB_USER` | PostgreSQL username | **Required** |
| `DB_PASSWORD` | PostgreSQL password | **Required** |
| `S3_BUCKET` | S3 bucket name | **Required** |
| `S3_ENDPOINT_URL` | S3 endpoint URL (e.g., `https://storage.yandexcloud.net`) | **Required** |
| `S3_REGION` | S3 region | `ru-central1` |
| `S3_ACCESS_KEY` | S3 Access Key | **Required** |
| `S3_SECRET_KEY` | S3 Secret Key | **Required** |
| `PROXYLINE_API_KEY` | ProxyLine API key (proxy rotation is disabled if unset) | Optional |
| `PROXYLINE_API_HOSTNAME` | ProxyLine API hostname | `panel.proxyline.net` |
| `PROXYLINE_TAG` | Tag used to filter ProxyLine HTTP proxies | `myreels` |
| `SENTRY_DSN` | Sentry DSN for error tracking and tracing (Sentry is disabled if unset) | Optional |
| `SENTRY_AUTH_TOKEN` | Sentry auth token for build-time source context upload | Optional |
| `KTOR_LOG_LEVEL` | Controls Logback logger levels (default `DEBUG` in `logback.xml`) and Ktor HTTP client logging / Sentry environment (`DEBUG` → client `LogLevel.ALL` + Sentry `development`; `WARN` → `LogLevel.HEADERS`; `INFO` or unset → `LogLevel.NONE` + Sentry `production`) | Optional |

> **Note:** Ktor reads JVM environment variables directly and does not automatically load a `.env` file. Export variables in your shell before running `./gradlew run` (e.g., `set -a; source .env; set +a`), or pass `--env-file .env` to `docker run`.

### Running Locally

```bash
# Clone the repository
git clone https://github.com/Bitnik212/simple-reels-api.git
cd simple-reels-api

# Export environment variables (for example, from .env)
set -a; source .env; set +a

# Run the server (Flyway migrations run automatically on startup)
./gradlew run
```

The server listens on `http://0.0.0.0:8086`.

### Running Unit Tests

Run the self-contained unit tests (no external database required for `OptionalFeaturesTest`, `ReelMediaIdTest`, and `UrlSignatureExpiredHandlingTest`):

```bash
./gradlew test --tests "moe.bitt.*"
```

---

## 📖 API Documentation

- **Base URL**: `http://localhost:8086`
- **Swagger UI**: `http://localhost:8086/docs`
- **OpenAPI Spec**: `http://localhost:8086/docs/documentation.yaml`

### Endpoints

#### 1. Get Reel Info

Returns metadata (`ShortcodeMedia`) for a specific Instagram Reel, fetching from Instagram and caching in PostgreSQL if not already stored.

- **URL**: `GET /reels/{reel_id}`
- **Path Parameters**:
  - `reel_id` (**Required**): Instagram reel shortcode or cached Instagram media ID.
- **Response**: `200 OK` (JSON `ShortcodeMedia` object) or `400 Bad Request` (`{"message": "..."}`).

#### 2. Download Reel

Validates any cached `video_url`, refreshes full metadata and re-downloads the Reel to S3 (`video/{media_id}.mp4`) if the URL signature has expired or the cached video is unreachable/invalid, and either redirects to the S3 URL or returns it as JSON.

- **URL**: `POST /reels/{reel_id}`
- **Path Parameters**:
  - `reel_id` (**Required**): Instagram reel shortcode or cached Instagram media ID.
- **Query Parameters**:
  - `redirect` (Optional, default: `true`): If `true`, responds with `302 Found` redirecting to the S3 URL. If `false`, returns JSON with the S3 URL.
- **Response**:
  - `302 Found` (when `redirect=true`)
  - `200 OK` with `{"url": "..."}` (when `redirect=false`)
  - `400 Bad Request` with `{"message": "..."}` on invalid `reel_id` or download failure

#### 3. Get Reels Metadata (Bulk)

Returns metadata for multiple Instagram Reels. Cached records are returned from PostgreSQL, and missing IDs are fetched concurrently and cached.

- **URL**: `GET /reels/metadata`
- **Query Parameters**:
  - `reel_ids` (**Required**): Comma-separated list of reel shortcodes or cached Instagram media IDs.
- **Response**: `200 OK` (JSON array of `ShortcodeMedia`) or `400 Bad Request` (`{"message": "..."}`).

#### 4. Search Reels

Searches cached Reels stored in PostgreSQL by caption text and/or shortcodes/media IDs. At least one query parameter must be provided.

- **URL**: `GET /reels/metadata/search`
- **Query Parameters**:
  - `text` (Optional): Case-insensitive substring to search inside the Reel caption.
  - `shortcodes` (Optional): Comma-separated list of shortcodes or media IDs to filter by.
- **Response**: `200 OK` (JSON array of `ShortcodeMedia`) or `400 Bad Request` (`{"message": "..."}`).

### Error Responses

All error responses return `400 Bad Request` with a JSON body:

```json
{
  "message": "Error description"
}
```

---

## 🐳 Docker Support

Build the fat JAR and Docker image locally:

```bash
./gradlew buildFatJar
docker build -t simple-reels-api .
```

Or pull the prebuilt image published by GitHub Actions on pushes to `main`:

```bash
docker pull ghcr.io/bitnik212/simple-reels-api:main
```

Run the container exposing port `8086` (matching `Application.kt`, which binds Netty to `8086`; note that `Dockerfile` currently declares `EXPOSE 8080/tcp` while the server listens on `8086`):

```bash
docker run -p 8086:8086 --env-file .env simple-reels-api
```

Or pass required variables explicitly:

```bash
docker run -p 8086:8086 \
  -e DB_URL=jdbc:postgresql://host.docker.internal:5432/postgres \
  -e DB_USER=postgres \
  -e DB_PASSWORD=postgres \
  -e S3_BUCKET=my-bucket \
  -e S3_ENDPOINT_URL=https://storage.yandexcloud.net \
  -e S3_ACCESS_KEY=xxx \
  -e S3_SECRET_KEY=xxx \
  simple-reels-api
```

---

## 🤝 Contributing

Feel free to open issues or submit pull requests. All contributions are welcome!

---

## 📜 License

Distributed under the MIT License. See [`LICENSE`](./LICENSE) for more information.

---
Created with ❤️ by [BittMoe](https://bitt.moe)
