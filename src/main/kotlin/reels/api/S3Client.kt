package moe.bitt.reels.api

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val STREAM_BUFFER_SIZE = 64 * 1024
private const val ERROR_SNIPPET_MAX_BYTES = 4096
private const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"
private val DEFAULT_MEDIA_TYPE = "application/octet-stream".toMediaType()

internal data class SignedPutRequest(
    val url: String,
    val hostHeader: String,
    val canonicalUri: String,
    val amzDate: String,
    val payloadSha256: String,
    val canonicalRequest: String,
    val stringToSign: String,
    val signature: String,
    val authorizationHeader: String
)

/**
 * Minimal AWS Signature Version 4 signer for path-style S3 PutObject requests.
 */
internal object AwsSigV4Signer {
    private const val ALGORITHM = "AWS4-HMAC-SHA256"
    private const val SERVICE = "s3"
    private const val TERMINATOR = "aws4_request"
    private const val SIGNED_HEADERS = "host;x-amz-content-sha256;x-amz-date"
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    private val AMZ_DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val DATE_STAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

    fun signPut(
        endpointUrl: String,
        bucket: String,
        key: String,
        region: String,
        accessKey: String,
        secretKey: String,
        payloadSha256: String,
        instant: Instant
    ): SignedPutRequest {
        val uri = URI.create(endpointUrl.trim().trimEnd('/'))
        val scheme = requireNotNull(uri.scheme?.lowercase()) {
            "S3 endpointUrl must include a scheme: $endpointUrl"
        }
        val rawHost = requireNotNull(uri.host?.lowercase()) {
            "S3 endpointUrl must include a host: $endpointUrl"
        }
        val formattedHost = if (':' in rawHost && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
        val isDefaultPort = uri.port == -1 ||
            (scheme == "http" && uri.port == 80) ||
            (scheme == "https" && uri.port == 443)
        val hostHeader = if (isDefaultPort) formattedHost else "$formattedHost:${uri.port}"

        val baseSegments = uri.path.orEmpty()
            .trim('/')
            .split('/')
            .filter { it.isNotEmpty() }
            .map(::encodeS3Segment)
        val bucketSegment = encodeS3Segment(bucket.trim('/'))
        val normalizedKey = key.trimStart('/')
        val keySegments = if (normalizedKey.isEmpty()) {
            emptyList()
        } else {
            normalizedKey.split('/').map(::encodeS3Segment)
        }
        val canonicalUri = "/" + (baseSegments + bucketSegment + keySegments).joinToString("/")
        val requestUrl = "$scheme://$hostHeader$canonicalUri"

        val amzDate = AMZ_DATE_FORMATTER.format(instant)
        val dateStamp = DATE_STAMP_FORMATTER.format(instant)

        val canonicalHeaders =
            "host:$hostHeader\nx-amz-content-sha256:$payloadSha256\nx-amz-date:$amzDate\n"
        val canonicalRequest = buildString {
            append("PUT\n")
            append(canonicalUri).append('\n')
            append('\n')
            append(canonicalHeaders).append('\n')
            append(SIGNED_HEADERS).append('\n')
            append(payloadSha256)
        }

        val credentialScope = "$dateStamp/$region/$SERVICE/$TERMINATOR"
        val canonicalRequestHash = sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(amzDate).append('\n')
            append(credentialScope).append('\n')
            append(canonicalRequestHash)
        }

        val kSecret = ("AWS4$secretKey").toByteArray(Charsets.UTF_8)
        val kDate = hmacSha256(kSecret, dateStamp)
        val kRegion = hmacSha256(kDate, region)
        val kService = hmacSha256(kRegion, SERVICE)
        val kSigning = hmacSha256(kService, TERMINATOR)
        val signature = hmacSha256(kSigning, stringToSign).toLowerHex()

        val authorizationHeader =
            "$ALGORITHM Credential=$accessKey/$credentialScope, SignedHeaders=$SIGNED_HEADERS, Signature=$signature"

        return SignedPutRequest(
            url = requestUrl,
            hostHeader = hostHeader,
            canonicalUri = canonicalUri,
            amzDate = amzDate,
            payloadSha256 = payloadSha256,
            canonicalRequest = canonicalRequest,
            stringToSign = stringToSign,
            signature = signature,
            authorizationHeader = authorizationHeader
        )
    }

    internal fun encodeS3Segment(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if ((c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            ) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_UPPER[c ushr 4])
                sb.append(HEX_UPPER[c and 0x0F])
            }
        }
        return sb.toString()
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_LOWER[v ushr 4]
            chars[i * 2 + 1] = HEX_LOWER[v and 0x0F]
        }
        return String(chars)
    }
}

/**
 * Lightweight path-style S3 PutObject client backed by OkHttp and AWS SigV4.
 */
class S3Client(
    private val bucket: String,
    private val endpointUrl: String,
    private val region: String,
    private val accessKey: String,
    private val secretKey: String,
    private val clock: Clock = Clock.systemUTC()
) : Closeable {

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    private fun objectUrl(key: String): String =
        "${endpointUrl.trimEnd('/')}/$bucket/${key.trimStart('/')}"

    fun putFile(file: File, key: String, contentType: String): String {
        val payloadSha256 = AwsSigV4Signer.sha256Hex(file)
        val mediaType = contentType.toMediaTypeOrNull() ?: DEFAULT_MEDIA_TYPE
        return executePut(
            key = key,
            payloadSha256 = payloadSha256,
            requestBody = file.asRequestBody(mediaType)
        )
    }

    fun putChannel(channel: ByteReadChannel, contentLength: Long, key: String, contentType: String): String {
        require(contentLength >= 0L) { "contentLength must be non-negative, got $contentLength" }
        val mediaType = contentType.toMediaTypeOrNull() ?: DEFAULT_MEDIA_TYPE
        val requestBody = object : RequestBody() {
            override fun contentType() = mediaType
            override fun contentLength() = contentLength
            override fun isOneShot() = true

            override fun writeTo(sink: BufferedSink) {
                channel.toInputStream().use { input ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                    }
                }
            }
        }
        return executePut(
            key = key,
            payloadSha256 = UNSIGNED_PAYLOAD,
            requestBody = requestBody
        )
    }

    private fun executePut(key: String, payloadSha256: String, requestBody: RequestBody): String {
        val signed = AwsSigV4Signer.signPut(
            endpointUrl = endpointUrl,
            bucket = bucket,
            key = key,
            region = region,
            accessKey = accessKey,
            secretKey = secretKey,
            payloadSha256 = payloadSha256,
            instant = Instant.now(clock)
        )

        val request = Request.Builder()
            .url(signed.url)
            .header("Host", signed.hostHeader)
            .header("x-amz-date", signed.amzDate)
            .header("x-amz-content-sha256", signed.payloadSha256)
            .header("Authorization", signed.authorizationHeader)
            .put(requestBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val snippet = response.body.byteStream().use { stream ->
                    val buf = ByteArray(ERROR_SNIPPET_MAX_BYTES)
                    var total = 0
                    while (total < buf.size) {
                        val read = stream.read(buf, total, buf.size - total)
                        if (read <= 0) break
                        total += read
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
                throw IOException("S3 PutObject failed with HTTP ${response.code} for key '$key': $snippet")
            }
        }

        return objectUrl(key)
    }

    override fun close() {
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }
}
