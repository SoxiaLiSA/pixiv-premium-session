package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.CryptoCompat
import ceui.pixiv.nana7mi.session.internal.MinimalJson
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * Built-in pure-JVM [AccountTokenRefresher] for Pixiv's OAuth 2.0 `/auth/token` endpoint.
 *
 * Refreshes borrowed refresh tokens completely independently from any host login state, adds
 * Pixiv's standard Android OAuth headers (`X-Client-Time`, `X-Client-Hash`, `App-OS`,
 * `App-OS-Version`, `App-Version`, `User-Agent`), and maps HTTP 400 `"Invalid refresh token"`
 * responses to [TokenRefreshOutcome.InvalidRefreshToken].
 *
 * Hosts that route Pixiv traffic through a custom proxy or SNI bypass can supply a custom
 * [httpTransport] or override [oauthBaseUrl].
 */
public class PixivOAuthTokenRefresher @JvmOverloads public constructor(
    private val httpTransport: PixShaftHttpTransport = PixShaftHttpTransport.default(),
    private val oauthBaseUrl: String = DEFAULT_OAUTH_BASE_URL,
    private val clientId: String = DEFAULT_PIXIV_ANDROID_CLIENT_ID,
    private val clientSecret: String = DEFAULT_PIXIV_ANDROID_CLIENT_SECRET,
    private val clock: SessionClock = SessionClock.SYSTEM,
) : AccountTokenRefresher {

    private val tokenUrl: String

    init {
        require(oauthBaseUrl.startsWith("https://") || oauthBaseUrl.startsWith("http://")) {
            "oauthBaseUrl must use HTTP(S): $oauthBaseUrl"
        }
        require(clientId.isNotBlank()) { "clientId must not be blank" }
        require(clientSecret.isNotBlank()) { "clientSecret must not be blank" }
        tokenUrl = oauthBaseUrl.trimEnd('/') + "/auth/token"
    }

    override suspend fun refresh(uid: Long, refreshToken: String): TokenRefreshOutcome {
        if (refreshToken.isBlank()) {
            return TokenRefreshOutcome.Failed(IllegalArgumentException("refreshToken must not be blank"))
        }
        return try {
            val clientTime = formatClientTime(Date(clock.wallTimeMillis()))
            val clientHash = CryptoCompat.md5Hex(clientTime + PIXIV_HASH_SECRET)
            val formBody = buildFormBody(
                listOf(
                    "client_id" to clientId,
                    "client_secret" to clientSecret,
                    "grant_type" to "refresh_token",
                    "refresh_token" to refreshToken,
                    "include_policy" to "true",
                ),
            )
            val request = PixShaftHttpRequest.create {
                method = "POST"
                url = tokenUrl
                header("Accept", "application/json")
                header("App-OS", DEFAULT_APP_OS)
                header("App-OS-Version", DEFAULT_APP_OS_VERSION)
                header("App-Version", DEFAULT_APP_VERSION)
                header("User-Agent", DEFAULT_USER_AGENT)
                header("X-Client-Time", clientTime)
                header("X-Client-Hash", clientHash)
                body(formBody, "application/x-www-form-urlencoded; charset=utf-8")
            }
            val response = httpTransport.execute(request)
            if (response.statusCode == PixivOAuthFailureMatcher.HTTP_BAD_REQUEST &&
                PixivOAuthFailureMatcher.isInvalidRefreshTokenError(response.body)
            ) {
                return TokenRefreshOutcome.InvalidRefreshToken(
                    IOException("Pixiv OAuth rejected refresh token (HTTP 400)"),
                )
            }
            if (!response.isSuccessful) {
                return TokenRefreshOutcome.Failed(
                    IOException("Pixiv OAuth refresh failed with HTTP ${response.statusCode}"),
                )
            }
            val root = MinimalJson.parseObject(response.body)
            val accessToken = MinimalJson.asString(root["access_token"])?.takeIf { it.isNotBlank() }
                ?: return TokenRefreshOutcome.Failed(IOException("Missing access_token in OAuth response"))
            val nextRefresh = MinimalJson.asString(root["refresh_token"])?.takeIf { it.isNotBlank() }
                ?: return TokenRefreshOutcome.Failed(IOException("Missing refresh_token in OAuth response"))
            val expiresIn = MinimalJson.asInt(root["expires_in"])?.takeIf { it >= 0 } ?: 3600
            val userObj = MinimalJson.asObject(root["user"])
            val reportedUid = MinimalJson.asLong(userObj?.get("id"))
            val reportedIsPremium = MinimalJson.asBoolean(userObj?.get("is_premium"))

            TokenRefreshOutcome.Success(
                RefreshedTokens.create {
                    this.accessToken = accessToken
                    this.refreshToken = nextRefresh
                    this.expiresInSeconds = expiresIn
                    this.reportedUid = reportedUid
                    this.reportedIsPremium = reportedIsPremium
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            TokenRefreshOutcome.Failed(error)
        }
    }

    public companion object {
        public const val DEFAULT_OAUTH_BASE_URL: String = "https://oauth.secure.pixiv.net/"
        public const val DEFAULT_PIXIV_ANDROID_CLIENT_ID: String = "MOBrBDS8blbauoSck0ZfDbtuzpyT"
        public const val DEFAULT_PIXIV_ANDROID_CLIENT_SECRET: String = "lsACyCD94FhDUtGTXi3QzcFE2uU1hqtDaKeqrdwj"

        private const val PIXIV_HASH_SECRET: String =
            "28c1fdd170a5204386cb1313c7077b34f83e4aaf4aa829ce78c231e05b0bae2c"
        private const val DEFAULT_APP_OS: String = "android"
        private const val DEFAULT_APP_OS_VERSION: String = "14"
        private const val DEFAULT_APP_VERSION: String = "6.120.0"
        private const val DEFAULT_USER_AGENT: String = "PixivAndroidApp/6.120.0 (Android 14; Pixel 8)"

        /**
         * API 21+ safe ISO-8601 timestamp with colon-separated UTC offset (avoids `XXX`, which
         * throws on Android API 21–23).
         */
        internal fun formatClientTime(date: Date): String {
            val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(date)
            val offset = stamp.takeLast(5)
            val withoutOffset = stamp.dropLast(5)
            return if (offset == "+0000" || offset == "-0000") {
                withoutOffset + "Z"
            } else {
                withoutOffset + offset.substring(0, 3) + ":" + offset.substring(3)
            }
        }

        @Suppress("DEPRECATION")
        private fun buildFormBody(params: List<Pair<String, String>>): String =
            params.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
    }
}
