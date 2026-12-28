package com.oanda.litechart.ainews

import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Shared priority-ordered multi-key HTTP executor for APIHub Investing.com & TradingView.
 *
 * Failover rules:
 * - Picks the first eligible key (strict priority order).
 * - HTTP 402, 403 quota exhausted, or 401 invalid: marks ONLY that key and fails over (max 2 switches).
 * - HTTP 429: puts ONLY that key on Retry-After cooldown and fails over AT MOST ONCE (protects pool on IP limits).
 * - HTTP 5xx, 400, 404, timeout, or offline: NO failover (server/network error isn't key-specific; offline refunds slot).
 */
internal object ApiHubPoolExecutor {
    private const val MAX_AUTH_OR_QUOTA_SWITCHES = 2
    private const val MAX_429_SWITCHES = 1

    suspend fun executePoolGet(
        provider: ApiHubProvider,
        keyType: ProviderKeyType,
        allowedPrefix: String,
        url: String,
        keyStore: SecureKeyStore,
        quotaManager: QuotaManager,
        httpClient: OkHttpClient
    ): AiNewsResult<String> {
        if (!url.startsWith(allowedPrefix)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Blocked unexpected host outside ${provider.displayName}."
            )
        }
        val keys = keyStore.getKeyList(keyType)
        if (keys.isEmpty()) {
            return AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "${provider.displayName} API key is not configured. Add it in AI Settings."
            )
        }

        val triedFps = HashSet<String>()
        var switchCount = 0
        var rateLimitSwitches = 0
        var lastFailure: AiNewsResult.Failure? = null

        while (true) {
            val reservation = quotaManager.reserveNextEligibleKey(provider, keys, triedFps)
            val allowed = when (reservation) {
                is PoolKeyReservation.Denied -> return lastFailure ?: AiNewsResult.Failure(
                    reservation.kind, reservation.message, retryAfterMs = reservation.retryAfterMs
                )
                is PoolKeyReservation.Allowed -> reservation
            }
            triedFps.add(allowed.fingerprint)

            when (val res = sendWithKey(provider, allowed.apiKey, allowed.fingerprint, url, quotaManager, httpClient)) {
                is AiNewsResult.Success -> return res
                is AiNewsResult.Failure -> {
                    lastFailure = res
                    val canSwitchQuota = res.kind == ProviderErrorKind.PAYMENT_REQUIRED_402 ||
                        res.kind == ProviderErrorKind.QUOTA_EXHAUSTED ||
                        res.kind == ProviderErrorKind.INVALID_KEY
                    val canSwitch429 = res.kind == ProviderErrorKind.RATE_LIMITED_429
                    when {
                        canSwitchQuota && switchCount < MAX_AUTH_OR_QUOTA_SWITCHES -> {
                            switchCount++
                            continue
                        }
                        canSwitch429 && rateLimitSwitches < MAX_429_SWITCHES && switchCount < MAX_AUTH_OR_QUOTA_SWITCHES -> {
                            rateLimitSwitches++
                            switchCount++
                            continue
                        }
                        else -> return res
                    }
                }
            }
        }
    }

    suspend fun executeSpecificKeyGet(
        provider: ApiHubProvider,
        rawKey: String,
        isFirstKey: Boolean,
        allowedPrefix: String,
        url: String,
        quotaManager: QuotaManager,
        httpClient: OkHttpClient
    ): AiNewsResult<String> {
        if (!url.startsWith(allowedPrefix)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Blocked unexpected host outside ${provider.displayName}."
            )
        }
        val reservation = quotaManager.reserveSpecificKey(provider, rawKey, isFirstKey)
        val allowed = when (reservation) {
            is PoolKeyReservation.Denied -> return AiNewsResult.Failure(
                reservation.kind, reservation.message, retryAfterMs = reservation.retryAfterMs
            )
            is PoolKeyReservation.Allowed -> reservation
        }
        return sendWithKey(provider, allowed.apiKey, allowed.fingerprint, url, quotaManager, httpClient)
    }

    private suspend fun sendWithKey(
        provider: ApiHubProvider,
        apiKey: String,
        fp: String,
        url: String,
        quotaManager: QuotaManager,
        httpClient: OkHttpClient
    ): AiNewsResult<String> {
        val name = provider.displayName
        val req = Request.Builder()
            .url(url)
            .get()
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Accept", "application/json")
            .build()

        return try {
            httpClient.awaitExecute(req).use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                when {
                    code in 200..299 -> {
                        quotaManager.recordKeySuccess(provider, fp)
                        AiNewsResult.Success(body)
                    }
                    code == 401 -> {
                        val msg = "$name authentication failed (HTTP 401). Key marked invalid."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        val msg = "$name returned HTTP 402 (payment required). Hard stop active on this key."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val lower = body.lowercase()
                        val isQuota = lower.contains("quota") || lower.contains("limit") || lower.contains("credit")
                        val kind = if (isQuota) ProviderErrorKind.QUOTA_EXHAUSTED else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                        val msg = if (isQuota) "$name quota exhausted (HTTP 403)." else "Access denied for $name endpoint (HTTP 403)."
                        quotaManager.recordKeyError(provider, fp, kind, msg)
                        AiNewsResult.Failure(kind, msg, httpCode = 403)
                    }
                    code == 404 || code == 405 || code == 501 -> {
                        val msg = "$name endpoint unavailable (HTTP $code)."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg, httpCode = code)
                    }
                    code == 429 -> {
                        val retryMs = MarketTextUtils.parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "$name rate limit reached (HTTP 429). Key cooling down."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    code == 400 -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "$name rejected request (HTTP 400): $detail"
                        else "$name rejected request (HTTP 400)."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.PARSE_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, msg, httpCode = 400)
                    }
                    else -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "$name request failed (HTTP $code): $detail"
                        else "$name request failed (HTTP $code)."
                        quotaManager.recordKeyError(provider, fp, ProviderErrorKind.NETWORK_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (e is UnknownHostException || e is java.net.ConnectException) {
                quotaManager.refundKeyCallOffline(provider, fp)
            }
            val reason = when (e) {
                is SocketTimeoutException -> "Timed out contacting $name API"
                is UnknownHostException -> "No internet or DNS error contacting $name (quota refunded)"
                is java.net.ConnectException -> "Could not connect to $name (quota refunded)"
                is SSLException -> "TLS/SSL error contacting $name (${e.javaClass.simpleName})"
                else -> "Network error contacting $name (${e.javaClass.simpleName})"
            }
            val msg = "$reason. Cached data preserved."
            quotaManager.recordKeyError(provider, fp, ProviderErrorKind.NETWORK_ERROR, msg)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }
}
