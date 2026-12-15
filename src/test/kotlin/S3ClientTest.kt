package moe.bitt

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.utils.io.ByteReadChannel
import moe.bitt.reels.api.AwsSigV4Signer
import moe.bitt.reels.api.S3Client
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class S3ClientTest {

    private data class CapturedRequest(
        val method: String,
        val rawPath: String,
        val host: String?,
        val contentType: String?,
        val contentLength: Long?,
        val amzDate: String?,
        val contentSha256: String?,
        val authorization: String?,
        val body: ByteArray
    )

    private fun withMockS3Server(
        statusCode: Int = 200,
        responseBody: String = "",
        block: (baseUrl: String, captured: MutableList<CapturedRequest>) -> Unit
    ) {
        val captured = mutableListOf<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            try {
                val bodyBytes = exchange.requestBody.use { it.readAllBytes() }
                val headers = exchange.requestHeaders
                captured.add(
                    CapturedRequest(
                        method = exchange.requestMethod,
                        rawPath = exchange.requestURI.rawPath,
                        host = headers.getFirst("Host"),
                        contentType = headers.getFirst("Content-Type"),
                        contentLength = headers.getFirst("Content-Length")?.toLongOrNull(),
                        amzDate = headers.getFirst("x-amz-date"),
                        contentSha256 = headers.getFirst("x-amz-content-sha256"),
                        authorization = headers.getFirst("Authorization"),
                        body = bodyBytes
                    )
                )
                val reply = responseBody.toByteArray(Charsets.UTF_8)
                if (reply.isEmpty()) {
                    exchange.sendResponseHeaders(statusCode, -1L)
                } else {
                    exchange.sendResponseHeaders(statusCode, reply.size.toLong())
                    exchange.responseBody.use { it.write(reply) }
                }
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            block(baseUrl, captured)
        } finally {
            server.stop(0)
        }
    }

    private fun computeExpectedSignature(
        secretKey: String,
        region: String,
        amzDate: String,
        host: String,
        canonicalUri: String,
        payloadSha256: String
    ): String {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun hmac(key: ByteArray, msg: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(msg.toByteArray(Charsets.UTF_8))
        }

        val dateStamp = amzDate.substring(0, 8)
        val canonicalRequest =
            "PUT\n$canonicalUri\n\nhost:$host\nx-amz-content-sha256:$payloadSha256\nx-amz-date:$amzDate\n\n" +
                "host;x-amz-content-sha256;x-amz-date\n$payloadSha256"
        val scope = "$dateStamp/$region/s3/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))}"

        val kDate = hmac("AWS4$secretKey".toByteArray(Charsets.UTF_8), dateStamp)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, "s3")
        val kSigning = hmac(kService, "aws4_request")
        return hmac(kSigning, stringToSign).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `AwsSigV4Signer produces exact AWS SigV4 canonical request and signature`() {
        val instant = Instant.parse("2026-12-15T03:45:10Z")
        val payloadHash = AwsSigV4Signer.sha256Hex("hello-reel-video".toByteArray(Charsets.UTF_8))

        assertEquals("bce121e3064a608a1b7dfa4222e8cf81ea5a84bc0eb6fac05a6587361effe239", payloadHash)

        val signed = AwsSigV4Signer.signPut(
            endpointUrl = "https://storage.yandexcloud.net/",
            bucket = "my-bucket",
            key = "video/123.mp4",
            region = "ru-central1",
            accessKey = "AKIAIOSFODNN7EXAMPLE",
            secretKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            payloadSha256 = payloadHash,
            instant = instant
        )

        assertEquals("https://storage.yandexcloud.net/my-bucket/video/123.mp4", signed.url)
        assertEquals("storage.yandexcloud.net", signed.hostHeader)
        assertEquals("/my-bucket/video/123.mp4", signed.canonicalUri)
        assertEquals("20261215T034510Z", signed.amzDate)
        assertEquals(
            "PUT\n/my-bucket/video/123.mp4\n\nhost:storage.yandexcloud.net\n" +
                "x-amz-content-sha256:$payloadHash\nx-amz-date:20261215T034510Z\n\n" +
                "host;x-amz-content-sha256;x-amz-date\n$payloadHash",
            signed.canonicalRequest
        )
        assertEquals(
            "AWS4-HMAC-SHA256\n20261215T034510Z\n20261215/ru-central1/s3/aws4_request\n" +
                "731eb9070daaa7a2163978c02dd2d06c315e56e13ae555f1eaa09efa5ef23e31",
            signed.stringToSign
        )
        assertEquals("1f2d4d688f8df3b2e2a1d1a182cf2555aec72530b3fef6b058802e2d943ef659", signed.signature)
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261215/ru-central1/s3/aws4_request, " +
                "SignedHeaders=host;x-amz-content-sha256;x-amz-date, " +
                "Signature=1f2d4d688f8df3b2e2a1d1a182cf2555aec72530b3fef6b058802e2d943ef659",
            signed.authorizationHeader
        )
    }

    @Test
    fun `AwsSigV4Signer handles URI encoding, base paths, and default vs non-default ports`() {
        val instant = Instant.parse("2026-12-15T03:45:10Z")

        val customPortAndBase = AwsSigV4Signer.signPut(
            endpointUrl = "http://127.0.0.1:9000/s3-proxy/",
            bucket = "my bucket",
            key = "/dir/a b+c~1_2.mp4",
            region = "us-east-1",
            accessKey = "test-ak",
            secretKey = "test-sk",
            payloadSha256 = "UNSIGNED-PAYLOAD",
            instant = instant
        )
        assertEquals("127.0.0.1:9000", customPortAndBase.hostHeader)
        assertEquals("/s3-proxy/my%20bucket/dir/a%20b%2Bc~1_2.mp4", customPortAndBase.canonicalUri)
        assertEquals("http://127.0.0.1:9000/s3-proxy/my%20bucket/dir/a%20b%2Bc~1_2.mp4", customPortAndBase.url)

        val defaultHttpsPort = AwsSigV4Signer.signPut(
            endpointUrl = "https://S3.EXAMPLE.COM:443",
            bucket = "reels",
            key = "video/1.mp4",
            region = "us-east-1",
            accessKey = "test-ak",
            secretKey = "test-sk",
            payloadSha256 = "UNSIGNED-PAYLOAD",
            instant = instant
        )
        assertEquals("s3.example.com", defaultHttpsPort.hostHeader)
        assertEquals("https://s3.example.com/reels/video/1.mp4", defaultHttpsPort.url)

        val defaultHttpPort = AwsSigV4Signer.signPut(
            endpointUrl = "http://s3.example.com:80",
            bucket = "reels",
            key = "video/1.mp4",
            region = "us-east-1",
            accessKey = "test-ak",
            secretKey = "test-sk",
            payloadSha256 = "UNSIGNED-PAYLOAD",
            instant = instant
        )
        assertEquals("s3.example.com", defaultHttpPort.hostHeader)
    }

    @Test
    fun `putFile streams file with exact SHA-256 and valid SigV4 headers`() {
        val payload = ByteArray(150_000) { (it % 251).toByte() }
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }
        val fixedClock = Clock.fixed(Instant.parse("2026-12-15T03:45:10Z"), ZoneOffset.UTC)

        val tempFile = File.createTempFile("s3-client-test-", ".mp4")
        try {
            tempFile.writeBytes(payload)

            withMockS3Server { baseUrl, captured ->
                S3Client(
                    bucket = "reels-bucket",
                    endpointUrl = "$baseUrl/",
                    region = "ru-central1",
                    accessKey = "test-access-key",
                    secretKey = "test-secret-key",
                    clock = fixedClock
                ).use { s3 ->
                    val returnedUrl = s3.putFile(
                        file = tempFile,
                        key = "video/3635454237195626389.mp4",
                        contentType = "video/mp4"
                    )

                    assertEquals("$baseUrl/reels-bucket/video/3635454237195626389.mp4", returnedUrl)
                    assertEquals(1, captured.size)

                    val req = captured.single()
                    val expectedHost = baseUrl.removePrefix("http://")
                    assertEquals("PUT", req.method)
                    assertEquals("/reels-bucket/video/3635454237195626389.mp4", req.rawPath)
                    assertEquals(expectedHost, req.host)
                    assertEquals("video/mp4", req.contentType)
                    assertEquals(payload.size.toLong(), req.contentLength)
                    assertEquals("20261215T034510Z", req.amzDate)
                    assertEquals(expectedSha256, req.contentSha256)
                    assertContentEquals(payload, req.body)

                    val expectedSig = computeExpectedSignature(
                        secretKey = "test-secret-key",
                        region = "ru-central1",
                        amzDate = "20261215T034510Z",
                        host = expectedHost,
                        canonicalUri = "/reels-bucket/video/3635454237195626389.mp4",
                        payloadSha256 = expectedSha256
                    )
                    assertEquals(
                        "AWS4-HMAC-SHA256 Credential=test-access-key/20261215/ru-central1/s3/aws4_request, " +
                            "SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=$expectedSig",
                        req.authorization
                    )
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `putChannel streams ByteReadChannel with UNSIGNED-PAYLOAD and valid SigV4 headers`() {
        val payload = ByteArray(140_000) { ((it * 7) % 253).toByte() }
        val fixedClock = Clock.fixed(Instant.parse("2026-12-15T04:00:00Z"), ZoneOffset.UTC)

        withMockS3Server { baseUrl, captured ->
            S3Client(
                bucket = "reels-bucket",
                endpointUrl = baseUrl,
                region = "us-east-1",
                accessKey = "ak-stream",
                secretKey = "sk-stream",
                clock = fixedClock
            ).use { s3 ->
                val returnedUrl = s3.putChannel(
                    channel = ByteReadChannel(payload),
                    contentLength = payload.size.toLong(),
                    key = "video/streamed.mp4",
                    contentType = "video/mp4"
                )

                assertEquals("$baseUrl/reels-bucket/video/streamed.mp4", returnedUrl)
                assertEquals(1, captured.size)

                val req = captured.single()
                val expectedHost = baseUrl.removePrefix("http://")
                assertEquals("PUT", req.method)
                assertEquals("/reels-bucket/video/streamed.mp4", req.rawPath)
                assertEquals("video/mp4", req.contentType)
                assertEquals(payload.size.toLong(), req.contentLength)
                assertEquals("20261215T040000Z", req.amzDate)
                assertEquals("UNSIGNED-PAYLOAD", req.contentSha256)
                assertContentEquals(payload, req.body)

                val expectedSig = computeExpectedSignature(
                    secretKey = "sk-stream",
                    region = "us-east-1",
                    amzDate = "20261215T040000Z",
                    host = expectedHost,
                    canonicalUri = "/reels-bucket/video/streamed.mp4",
                    payloadSha256 = "UNSIGNED-PAYLOAD"
                )
                assertEquals(
                    "AWS4-HMAC-SHA256 Credential=ak-stream/20261215/us-east-1/s3/aws4_request, " +
                        "SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=$expectedSig",
                    req.authorization
                )

                assertFailsWith<IllegalArgumentException> {
                    s3.putChannel(
                        channel = ByteReadChannel(ByteArray(0)),
                        contentLength = -1L,
                        key = "video/invalid.mp4",
                        contentType = "video/mp4"
                    )
                }
            }
        }
    }

    @Test
    fun `non-2xx S3 response throws IOException with status and body snippet`() {
        val errorXml = "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>"
        withMockS3Server(statusCode = 403, responseBody = errorXml) { baseUrl, _ ->
            S3Client(
                bucket = "reels-bucket",
                endpointUrl = baseUrl,
                region = "ru-central1",
                accessKey = "ak",
                secretKey = "sk"
            ).use { s3 ->
                val ex = assertFailsWith<IOException> {
                    s3.putChannel(
                        channel = ByteReadChannel("abc".toByteArray()),
                        contentLength = 3L,
                        key = "video/denied.mp4",
                        contentType = "video/mp4"
                    )
                }
                val msg = ex.message.orEmpty()
                assertTrue(msg.contains("403"), "Expected HTTP 403 in message: $msg")
                assertTrue(msg.contains("AccessDenied"), "Expected body snippet in message: $msg")
            }
        }
    }
}
