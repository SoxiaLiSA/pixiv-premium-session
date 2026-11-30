package ceui.pixiv.nana7mi.session

import kotlinx.coroutines.CancellationException

/**
 * Pure-JVM matcher for Pixiv's HTTP 400 OAuth token expiration payloads, decoupled from any
 * specific HTTP client (Retrofit, OkHttp, Ktor, JDK HttpClient).
 */
public object PixivOAuthFailureMatcher {

    /** HTTP status code Pixiv app-api returns for OAuth access/refresh token errors. */
    public const val HTTP_BAD_REQUEST: Int = 400

    /** Substring emitted by Pixiv app-api when an access token is expired or rejected. */
    public const val OAUTH_PROCESS_ERROR: String = "Error occurred at the OAuth process"

    /** Substring emitted by Pixiv when a refresh token has been revoked or invalidated. */
    public const val INVALID_REFRESH_TOKEN_ERROR: String = "Invalid refresh token"

    /** Returns `true` when [errorBody] contains [OAUTH_PROCESS_ERROR]. */
    @JvmStatic
    public fun isOAuthProcessError(errorBody: String?): Boolean =
        errorBody != null && errorBody.contains(OAUTH_PROCESS_ERROR)

    /** Returns `true` when [errorBody] contains [INVALID_REFRESH_TOKEN_ERROR]. */
    @JvmStatic
    public fun isInvalidRefreshTokenError(errorBody: String?): Boolean =
        errorBody != null && errorBody.contains(INVALID_REFRESH_TOKEN_ERROR)

    /**
     * Returns `true` when an upstream response matches Pixiv's HTTP 400 OAuth token failure
     * contract and is eligible for a single reactive refresh-and-replay cycle.
     */
    @JvmStatic
    public fun isAccessTokenExpired(httpStatus: Int, errorBody: String?): Boolean =
        httpStatus == HTTP_BAD_REQUEST &&
            (isOAuthProcessError(errorBody) || isInvalidRefreshTokenError(errorBody))

    /**
     * Creates an [AuthFailureClassifier] that walks the throwable's cycle-safe cause chain for the
     * first HTTP exception recognized by [httpStatus].
     *
     * [errorBody] is invoked lazily **only** when [httpStatus] returns [HTTP_BAD_REQUEST] (`400`),
     * preventing single-shot HTTP error streams on non-400 failures from being consumed unnecessarily.
     */
    @JvmStatic
    public fun classifier(
        httpStatus: (Throwable) -> Int?,
        errorBody: (Throwable) -> String?,
    ): AuthFailureClassifier = AuthFailureClassifier { error ->
        val match = generateSequence(error) { current ->
            current.cause?.takeUnless { it === current }
        }
            .mapNotNull { candidate ->
                httpStatus(candidate)?.let { status -> candidate to status }
            }
            .firstOrNull()
            ?: return@AuthFailureClassifier false
        val (httpError, status) = match
        if (status != HTTP_BAD_REQUEST) return@AuthFailureClassifier false
        val body = try {
            errorBody(httpError)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        isAccessTokenExpired(status, body)
    }
}
