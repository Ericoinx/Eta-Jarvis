package io.github.mangi.eta.agent.model.provider.kaggle

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.NetworkRetry
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.KaggleCredentialStore
import java.security.MessageDigest
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * "Kaggle (direct)": the app talks straight to the Kaggle Model Proxy (OpenAI-compatible
 * chat/completions), no server in between.
 *
 * The user's long-lived Kaggle API token (KGAT_...) mints a short-lived proxy token with
 * `CreateDefaultModelProxyToken`; requests then carry `Authorization: Bearer <proxy token>`.
 * The proxy token is cached in memory and encrypted on disk, refreshed [REFRESH_BEFORE_EXPIRY_MS]
 * before it expires, and re-minted once when the proxy answers 401.
 */
internal object KaggleModelProxy {
    const val DEFAULT_BASE_URL = "https://mp-staging.kaggle.net/models/openapi/v1"
    const val MINT_URL = "https://api.kaggle.com/v1/models.ModelProxyApiService/CreateDefaultModelProxyToken"
    const val REFRESH_BEFORE_EXPIRY_MS = 10 * 60_000L
    /** Used when the mint response has no parsable expiry. */
    private const val DEFAULT_LIFETIME_MS = 60 * 60_000L
    private const val OPENAPI_SUFFIX = "/openapi/v1"

    data class Session(val token: String, val baseUrl: String, val expiresAtMs: Long, val owner: String = "") {
        fun fresh(nowMs: Long): Boolean = token.isNotBlank() && expiresAtMs - nowMs > REFRESH_BEFORE_EXPIRY_MS
    }

    @Volatile private var cached: Session? = null
    private val lock = Any()

    /** Mint call; replaceable in tests. Returns the raw JSON body. */
    @Volatile internal var mint: (apiToken: String) -> String = ::mintOverHttp
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var persist: Boolean = true

    fun isKaggle(providerId: String?, baseUrl: String?): Boolean {
        if (providerId == io.github.mangi.eta.data.provider.BuiltinProviders.KAGGLE_ID) return true
        val host = baseUrl?.trim()?.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "kaggle.net" || host.endsWith(".kaggle.net")
    }

    /** The real Kaggle API token for a provider's API key field ([KaggleCredentialStore.SENTINEL] or a raw token). */
    fun apiToken(apiKeyField: String): String {
        val field = apiKeyField.trim()
        val token = if (field == KaggleCredentialStore.SENTINEL || field.isEmpty()) {
            KaggleCredentialStore.apiToken()
        } else field
        return token?.takeIf { it.isNotBlank() } ?: throw AgentModelFailure(
            "KAGGLE_TOKEN_MISSING",
            false,
            "Kaggle (direct): enter your Kaggle API token (KGAT_...) in the provider settings.",
        )
    }

    /** A valid proxy session; mints a new token when none is cached, it expires soon, or [forceRefresh]. */
    fun session(apiKeyField: String, forceRefresh: Boolean = false): Session {
        val apiToken = apiToken(apiKeyField)
        val owner = fingerprint(apiToken)
        synchronized(lock) {
            val now = clock()
            if (!forceRefresh) {
                cached?.takeIf { it.owner == owner && it.fresh(now) }?.let { return it }
                restore()?.takeIf { it.owner == owner && it.fresh(now) }?.let {
                    cached = it
                    return it
                }
            }
            val minted = parseMintResponse(mint(apiToken), now).copy(owner = owner)
            cached = minted
            if (persist) runCatching { KaggleCredentialStore.setProxyToken(serialize(minted)) }
            runCatching {
                AndroidAgentLogger.info(
                    "Kaggle direct proxy token minted; valid for ${(minted.expiresAtMs - now) / 60_000} min",
                )
            }
            return minted
        }
    }

    /** Drops the cached proxy token (for example after the API token changed). */
    fun invalidate() {
        synchronized(lock) {
            cached = null
            if (persist) runCatching { KaggleCredentialStore.clearProxyToken() }
        }
    }

    /** chat/completions URL for a session. */
    fun chatCompletionsUrl(session: Session): String = session.baseUrl.trimEnd('/') + "/chat/completions"

    fun modelsUrl(session: Session): String = session.baseUrl.trimEnd('/') + "/models"

    /** Parses `{token, baseUri, expiryTime}`; the base URL gets `/openapi/v1` appended. */
    internal fun parseMintResponse(body: String, nowMs: Long): Session {
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: throw AgentModelFailure("KAGGLE_TOKEN_MINT", true, "Kaggle (direct): unreadable token response")
        val token = json.optString("token").trim()
        if (token.isEmpty()) throw AgentModelFailure("KAGGLE_TOKEN_MINT", true, "Kaggle (direct): no token in response")
        val baseUrl = openApiBase(json.optString("baseUri"))
        val expiry = json.optString("expiryTime").trim().takeIf { it.isNotEmpty() }
            ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
            ?: (nowMs + DEFAULT_LIFETIME_MS)
        return Session(token = token, baseUrl = baseUrl, expiresAtMs = expiry)
    }

    /** `https://host/models` → `https://host/models/openapi/v1`; blank or invalid → [DEFAULT_BASE_URL]. */
    internal fun openApiBase(baseUri: String?): String {
        val trimmed = baseUri?.trim()?.trimEnd('/').orEmpty()
        val url = trimmed.toHttpUrlOrNull() ?: return DEFAULT_BASE_URL
        if (url.scheme != "https") return DEFAULT_BASE_URL
        return if (trimmed.endsWith(OPENAPI_SUFFIX)) trimmed else trimmed + OPENAPI_SUFFIX
    }

    private fun mintOverHttp(apiToken: String): String {
        val request = Request.Builder()
            .url(MINT_URL)
            .header("Authorization", "Bearer $apiToken")
            .header("Accept", "application/json")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        NetworkRetry.execute(AgentHttpClient.client, request).use { response ->
            val body = response.body.string()
            when {
                response.code == 401 || response.code == 403 -> throw AgentModelFailure(
                    "KAGGLE_TOKEN_REJECTED",
                    false,
                    "Kaggle (direct): the Kaggle API token was rejected (HTTP ${response.code}). Check it in the provider settings.",
                )
                !response.isSuccessful -> throw AgentModelFailure(
                    "KAGGLE_TOKEN_MINT",
                    NetworkRetry.isRetryableStatus(response.code),
                    "Kaggle (direct): token request failed (HTTP ${response.code})",
                )
            }
            return body
        }
    }

    private fun restore(): Session? {
        if (!persist) return null
        val raw = runCatching { KaggleCredentialStore.proxyToken() }.getOrNull() ?: return null
        return runCatching {
            val json = JSONObject(raw)
            Session(
                token = json.getString("token"),
                baseUrl = json.getString("baseUrl"),
                expiresAtMs = json.getLong("expiresAtMs"),
                owner = json.optString("owner"),
            )
        }.getOrNull()
    }

    private fun serialize(session: Session): String = JSONObject()
        .put("token", session.token)
        .put("baseUrl", session.baseUrl)
        .put("expiresAtMs", session.expiresAtMs)
        .put("owner", session.owner)
        .toString()

    private fun fingerprint(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).take(8)
            .joinToString("") { "%02x".format(it) }

    internal fun resetForTest() {
        synchronized(lock) { cached = null }
    }
}
