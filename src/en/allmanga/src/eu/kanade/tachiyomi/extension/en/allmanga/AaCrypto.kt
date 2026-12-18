package eu.kanade.tachiyomi.extension.en.allmanga

import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Handles the AllManga (`mkissa.to`) client-crypto bootstrap, request signing (`aaReq`),
 * and `tobeparsed` AES-256-GCM payload decryption for `chapterPages` GraphQL queries.
 */
internal class AaCrypto(
    private val baseUrl: String,
) {
    private val mutex = Mutex()
    private var cachedKey: SessionKey? = null

    private val maskBytes: ByteArray by lazy { deriveMask(BUILD_ID) }

    suspend fun invalidate() {
        mutex.withLock {
            cachedKey = null
        }
    }

    suspend fun buildExtensions(
        client: OkHttpClient,
        queryHash: String,
        requiresSigning: Boolean,
        captchaToken: String? = null,
    ): JsonObject {
        val aaReq = if (requiresSigning) {
            signQuery(client, queryHash)
        } else {
            null
        }

        return buildJsonObject {
            put(
                "persistedQuery",
                buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", queryHash)
                },
            )
            if (requiresSigning && aaReq != null) {
                put("k", CONTENT_LANE)
                put("aaReq", aaReq)
            }
            if (!captchaToken.isNullOrBlank()) {
                put(
                    "captcha",
                    buildJsonObject {
                        put("token", captchaToken)
                        put("provider", TURNSTILE_PROVIDER)
                    },
                )
            }
        }
    }

    private suspend fun signQuery(client: OkHttpClient, queryHash: String): String {
        val key = getOrFetchSessionKey(client)
        val ts = (System.currentTimeMillis() / TS_BUCKET_MS) * TS_BUCKET_MS
        val iv = "${key.epoch}:$BUILD_ID:$queryHash:$ts:$CONTENT_LANE"
            .encodeUtf8()
            .sha256()
            .toByteArray()
            .copyOfRange(0, GCM_IV_BYTES)

        val payloadJson = AaReqPayload(
            v = 1,
            ts = ts,
            epoch = key.epoch,
            buildId = BUILD_ID,
            qh = queryHash,
            lane = CONTENT_LANE,
        ).toJsonString()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key.aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val encrypted = cipher.doFinal(payloadJson.toByteArray(Charsets.UTF_8))

        val out = ByteArray(1 + iv.size + encrypted.size)
        out[0] = 1
        iv.copyInto(out, destinationOffset = 1)
        encrypted.copyInto(out, destinationOffset = 1 + iv.size)
        return out.toByteString().base64()
    }

    suspend fun decryptToBeParsed(client: OkHttpClient, encoded: String): String {
        val raw = encoded.decodeBase64()?.toByteArray()
            ?: throw IOException("Invalid encrypted chapter payload")
        if (raw.size <= 1 + GCM_IV_BYTES + GCM_TAG_BYTES || raw[0].toInt() != 1) {
            throw IOException("Unsupported encrypted chapter payload version")
        }

        val iv = raw.copyOfRange(1, 1 + GCM_IV_BYTES)
        val cipherAndTag = raw.copyOfRange(1 + GCM_IV_BYTES, raw.size)

        return try {
            decryptGcm(getOrFetchSessionKey(client).aesKey, iv, cipherAndTag)
        } catch (_: Exception) {
            invalidate()
            val refreshed = getOrFetchSessionKey(client)
            decryptGcm(refreshed.aesKey, iv, cipherAndTag)
        }
    }

    private fun decryptGcm(key: SecretKeySpec, iv: ByteArray, cipherAndTag: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val plain = cipher.doFinal(cipherAndTag)
        return plain.toString(Charsets.UTF_8)
    }

    private suspend fun getOrFetchSessionKey(client: OkHttpClient): SessionKey = mutex.withLock {
        val now = System.currentTimeMillis()
        cachedKey?.takeIf { it.switchAt <= 0L || now < it.switchAt }?.let { return@withLock it }

        val currentEpoch = now / EPOCH_STEP_MS
        val epochs = if (currentEpoch > 0L && (now - currentEpoch * EPOCH_STEP_MS) < EPOCH_GRACE_MS) {
            listOf(currentEpoch - 1L, currentEpoch)
        } else {
            listOf(currentEpoch)
        }

        var lastError: Throwable? = null
        for (epoch in epochs) {
            try {
                val fetched = fetchBootstrapKey(client, epoch)
                cachedKey = fetched
                return@withLock fetched
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IOException("Failed to bootstrap AllManga crypto session", lastError)
    }

    private suspend fun fetchBootstrapKey(client: OkHttpClient, epoch: Long): SessionKey {
        val siteHost = baseUrl.toHttpUrl().host.removePrefix("www.")
        val maskByteString = maskBytes.toByteString()
        val saltedMask = "$BOOT_PREFIX$BUILD_ID".encodeUtf8().hmacSha256(maskByteString)
        val bootMessage = "$CONTENT_LANE/$KEY_GROUP/$epoch/$BUILD_ID/$siteHost"
        val bootHeader = bootMessage.encodeUtf8().hmacSha256(saltedMask).hex()

        val bootUrl = "$API_ORIGIN$BOOTSTRAP_PATH".toHttpUrl().newBuilder()
            .addQueryParameter("buildId", BUILD_ID)
            .addQueryParameter("k", CONTENT_LANE)
            .build()

        val headers = Headers.Builder()
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .set("x-build-id", BUILD_ID)
            .set("x-aa-boot", bootHeader)
            .build()

        val response = client.get(bootUrl, headers, Fetch.XHR, CacheControl.FORCE_NETWORK)
        val dto = response.parseAs<BootstrapResponseDto>()
        val partB = dto.partB.decodeBase64()?.toByteArray()
            ?: throw IOException("Invalid bootstrap key payload")
        if (partB.size < KEY_LENGTH) {
            throw IOException("Bootstrap key too short")
        }

        val aesBytes = ByteArray(KEY_LENGTH) { i ->
            (partB[i].toInt() xor maskBytes[i % maskBytes.size].toInt()).toByte()
        }

        return SessionKey(
            epoch = dto.epoch,
            switchAt = dto.switchAt ?: 0L,
            aesKey = SecretKeySpec(aesBytes, "AES"),
        )
    }

    private fun deriveMask(buildId: String): ByteArray {
        val salt = ByteArray(KEY_LENGTH)
        for (i in 0 until KEY_LENGTH) {
            val ch = buildId[i % buildId.length].code
            salt[i] = (ch xor ((i * SALT_MUL + SALT_ADD) and 0xFF)).toByte()
        }

        val mask = ByteArray(KEY_LENGTH)
        VM_FRAGMENTS.forEachIndexed { fragmentIdx, encoded ->
            val fragment = encoded.decodeBase64()?.toByteArray()
                ?: error("Invalid mask fragment")
            val offset = fragmentIdx * FRAGMENT_SIZE
            for (j in 0 until FRAGMENT_SIZE) {
                val decoded = fragment[j].toInt() xor salt[offset + j].toInt()
                val tweak = (fragmentIdx * FRAG_MUL + j * FRAG_ADD) and 0xFF
                mask[offset + j] = (decoded xor tweak).toByte()
            }
        }
        return mask
    }

    private class SessionKey(
        val epoch: Long,
        val switchAt: Long,
        val aesKey: SecretKeySpec,
    )

    @Serializable
    private class BootstrapResponseDto(
        val epoch: Long,
        val switchAt: Long? = null,
        val partB: String,
    )

    @Serializable
    private class AaReqPayload(
        @Suppress("unused") val v: Int,
        @Suppress("unused") val ts: Long,
        @Suppress("unused") val epoch: Long,
        @Suppress("unused") val buildId: String,
        @Suppress("unused") val qh: String,
        @SerialName("k") @Suppress("unused") val lane: String,
    )

    companion object {
        const val API_ORIGIN = "https://api.mkissa.net"
        const val API_URL = "$API_ORIGIN/api"
        const val BUILD_ID = "194"
        const val CONTENT_LANE = "k9"
        const val TURNSTILE_SITE_KEY = "0x4AAAAAADXpHZ1lTeqKwhch"
        const val TURNSTILE_PROVIDER = "turnstile1"

        val RETRYABLE_CRYPTO_ERRORS = setOf(
            "AA_CRYPTO_MISSING",
            "AA_CRYPTO_EXPIRED",
            "AA_CRYPTO_STALE",
            "AA_CRYPTO_MISSING_BUILD",
            "AA_CRYPTO_BUILD_MISMATCH",
            "AA_CRYPTO_LANE_MISMATCH",
            "AA_CRYPTO_QUERY_MISMATCH",
            "AA_CRYPTO_MISSING_LANE",
        )

        private const val BOOTSTRAP_PATH = "/client-crypto/v1/bootstrap"
        private const val KEY_GROUP = "mkissa"
        private const val BOOT_PREFIX = "5QBMvTG:"
        private const val EPOCH_STEP_MS = 315_360_000_000L
        private const val EPOCH_GRACE_MS = 86_400_000L
        private const val TS_BUCKET_MS = 300_000L
        private const val KEY_LENGTH = 32
        private const val FRAGMENT_SIZE = 8
        private const val SALT_MUL = 178
        private const val SALT_ADD = 186
        private const val FRAG_MUL = 102
        private const val FRAG_ADD = 196
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val GCM_TAG_BITS = 128

        private val VM_FRAGMENTS = listOf(
            "NKe0NQ0FK68=",
            "3Lk7k/fAQC8=",
            "444mAPtxkZ0=",
            "FQ4enDwLmf8=",
        )
    }
}
