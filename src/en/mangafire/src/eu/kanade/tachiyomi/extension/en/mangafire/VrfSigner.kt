package eu.kanade.tachiyomi.extension.en.mangafire

import android.util.Base64
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VrfSigner {
    @Volatile
    private var clockOffsetSeconds: Long = 0L

    fun interceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!request.url.encodedPath.startsWith("/api/v2/")) {
            return@Interceptor chain.proceed(request)
        }

        val signedRequest = signRequest(request)
        val response = chain.proceed(signedRequest)

        if (response.code == 403) {
            val bodyPreview = response.peekBody(512).string()
            if ("token_expired" in bodyPreview || "invalid_token" in bodyPreview) {
                val serverDate = response.headers.getDate("Date")
                if (serverDate != null) {
                    clockOffsetSeconds = (serverDate.time - System.currentTimeMillis()) / 1000L
                    response.close()
                    val retried = chain.proceed(signRequest(request))
                    return@Interceptor decryptIfNeeded(retried)
                }
            }
        }

        decryptIfNeeded(response)
    }

    private fun signRequest(request: Request): Request {
        val url = request.url
        val pathAndQuery = buildString {
            append(url.encodedPath)
            url.encodedQuery?.let {
                append('?')
                append(it)
            }
        }

        val token = sign(pathAndQuery)
        val newUrl = url.newBuilder()
            .addQueryParameter("vrf", token)
            .build()

        return request.newBuilder().url(newUrl).build()
    }

    fun sign(pathAndQuery: String): String {
        val timeSeconds = (System.currentTimeMillis() / 1000L) + clockOffsetSeconds
        val bucket = (timeSeconds / TIME_STEP_SECONDS).toString(36)
        val payload = "$bucket\n$pathAndQuery".toByteArray(Charsets.UTF_8)

        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(HMAC_KEY, "HmacSHA256"))
        }.doFinal(payload)

        val truncatedMac = mac.copyOfRange(0, MAC_BYTES)
        val encodedMac = Base64.encodeToString(
            truncatedMac,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        return "$TOKEN_PREFIX.$bucket.$encodedMac"
    }

    private fun decryptIfNeeded(response: Response): Response {
        if (response.header("x-enc") != "1") {
            return response
        }

        val encryptedBytes = response.body.bytes()
        if (encryptedBytes.size <= IV_LENGTH + TAG_LENGTH) {
            return response.newBuilder()
                .body(encryptedBytes.toResponseBody(response.body.contentType()))
                .build()
        }

        val iv = encryptedBytes.copyOfRange(0, IV_LENGTH)
        val ciphertextWithTag = encryptedBytes.copyOfRange(IV_LENGTH, encryptedBytes.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(AES_KEY, "AES"),
            GCMParameterSpec(TAG_LENGTH * 8, iv),
        )
        val plain = cipher.doFinal(ciphertextWithTag)
        val jsonBytes = decompressIfNeeded(plain)

        return response.newBuilder()
            .removeHeader("x-enc")
            .body(jsonBytes.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    private fun decompressIfNeeded(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        val first = data[0].toInt() and 0xFF
        if (first == 0x7B || first == 0x5B) {
            return data
        }
        if (data.size >= 2 && first == 0x1F && (data[1].toInt() and 0xFF) == 0x8B) {
            return GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
        }
        val inflater = Inflater(true)
        return try {
            InflaterInputStream(ByteArrayInputStream(data), inflater).use { it.readBytes() }
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val TIME_STEP_SECONDS = 600L
        private const val MAC_BYTES = 12
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH = 16
        private const val TOKEN_PREFIX = "utl"

        private val HMAC_KEY = Base64.decode(
            "CUoPicmCTcHDmGfeWtN2wBc/T0hVTTvtgIcy3nATLpY=",
            Base64.DEFAULT,
        )

        private val AES_KEY = Base64.decode(
            "tgzq6LAD+dLkTijNlryQsEHGdbBaIGK7rUYDLuJ4Psc=",
            Base64.DEFAULT,
        )
    }
}
