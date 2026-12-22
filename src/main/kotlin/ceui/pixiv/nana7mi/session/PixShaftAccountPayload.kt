package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.MinimalJson
import java.util.Objects

/**
 * Built-in minimal, PII-free Pixiv account payload managed by [PixShaftBorrowClient].
 *
 * Mirrors PixShaft's zero-PII wire shape for `/v1/account/nana7mi` and `/v1/account/online`:
 * carries only OAuth token fields and `{ id, is_premium }`. All secret fields are redacted in
 * [toString].
 */
public class PixShaftAccountPayload private constructor(
    public val uid: Long,
    public val accessToken: String,
    public val refreshToken: String,
    public val expiresInSeconds: Int?,
    public val tokenType: String?,
    public val scope: String?,
    public val isPremium: Boolean?,
) {
    /** Creates a mutable [Builder] copied from this payload. */
    public fun newBuilder(): Builder = Builder()
        .uid(uid)
        .accessToken(accessToken)
        .refreshToken(refreshToken)
        .expiresInSeconds(expiresInSeconds)
        .tokenType(tokenType)
        .scope(scope)
        .isPremium(isPremium)

    internal fun toWireMap(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        map["access_token"] = accessToken
        map["refresh_token"] = refreshToken
        if (expiresInSeconds != null && expiresInSeconds > 0) map["expires_in"] = expiresInSeconds
        if (!tokenType.isNullOrBlank()) map["token_type"] = tokenType
        if (!scope.isNullOrBlank()) map["scope"] = scope
        val user = LinkedHashMap<String, Any?>()
        user["id"] = uid
        if (isPremium != null) user["is_premium"] = isPremium
        map["user"] = user
        return map
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixShaftAccountPayload) return false
        return uid == other.uid &&
            accessToken == other.accessToken &&
            refreshToken == other.refreshToken &&
            expiresInSeconds == other.expiresInSeconds &&
            tokenType == other.tokenType &&
            scope == other.scope &&
            isPremium == other.isPremium
    }

    override fun hashCode(): Int = Objects.hash(
        uid,
        accessToken,
        refreshToken,
        expiresInSeconds,
        tokenType,
        scope,
        isPremium,
    )

    override fun toString(): String =
        "PixShaftAccountPayload(uid=$uid, accessToken=<redacted>, refreshToken=<redacted>, " +
            "expiresInSeconds=$expiresInSeconds, isPremium=$isPremium)"

    @Nana7miDsl
    public class Builder {
        public var uid: Long = 0L
        public var accessToken: String = ""
        public var refreshToken: String = ""
        public var expiresInSeconds: Int? = null
        public var tokenType: String? = null
        public var scope: String? = null
        public var isPremium: Boolean? = null

        public fun uid(uid: Long): Builder = apply { this.uid = uid }
        public fun accessToken(token: String): Builder = apply { this.accessToken = token }
        public fun refreshToken(token: String): Builder = apply { this.refreshToken = token }
        public fun expiresInSeconds(seconds: Int?): Builder = apply { this.expiresInSeconds = seconds }
        public fun tokenType(type: String?): Builder = apply { this.tokenType = type }
        public fun scope(scope: String?): Builder = apply { this.scope = scope }
        public fun isPremium(premium: Boolean?): Builder = apply { this.isPremium = premium }

        public fun build(): PixShaftAccountPayload {
            require(uid > 0L) { "uid must be positive" }
            require(accessToken.isNotBlank()) { "accessToken must not be blank" }
            require(refreshToken.isNotBlank()) { "refreshToken must not be blank" }
            return PixShaftAccountPayload(
                uid = uid,
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresInSeconds = expiresInSeconds,
                tokenType = tokenType,
                scope = scope,
                isPremium = isPremium,
            )
        }
    }

    public companion object {
        /** Built-in [AccountPayloadUpdater] preserving existing metadata and applying [MembershipPolicy.merge]. */
        @JvmField
        public val PAYLOAD_UPDATER: AccountPayloadUpdater<PixShaftAccountPayload> =
            AccountPayloadUpdater { previous, tokens, attributedPremium ->
                previous.newBuilder()
                    .accessToken(tokens.accessToken)
                    .refreshToken(tokens.refreshToken)
                    .expiresInSeconds(tokens.expiresInSeconds)
                    .isPremium(MembershipPolicy.merge(previous.isPremium, attributedPremium))
                    .build()
            }

        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): PixShaftAccountPayload =
            Builder().apply(block).build()

        internal fun fromWireMap(raw: Map<String, Any?>, fallbackUid: Long = 0L): PixShaftAccountPayload? {
            val accessToken = MinimalJson.asString(raw["access_token"])?.takeIf { it.isNotBlank() } ?: return null
            val refreshToken = MinimalJson.asString(raw["refresh_token"])?.takeIf { it.isNotBlank() } ?: return null
            val userObj = MinimalJson.asObject(raw["user"])
            val userUid = MinimalJson.asLong(userObj?.get("id"))
            val resolvedUid = userUid ?: fallbackUid
            if (resolvedUid <= 0L) return null
            if (fallbackUid > 0L && userUid != null && userUid != fallbackUid) return null
            return PixShaftAccountPayload(
                uid = resolvedUid,
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresInSeconds = MinimalJson.asInt(raw["expires_in"])?.takeIf { it > 0 },
                tokenType = MinimalJson.asString(raw["token_type"]),
                scope = MinimalJson.asString(raw["scope"]),
                isPremium = MinimalJson.asBoolean(userObj?.get("is_premium")),
            )
        }
    }
}
