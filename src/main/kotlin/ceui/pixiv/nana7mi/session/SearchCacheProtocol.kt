package ceui.pixiv.nana7mi.session

import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.Objects

/** Search domain identifier shared across clients participating in the L1 search cache. */
public enum class SearchCacheKind(public val wire: String) {
    ILLUST("illust"),
    NOVEL("novel"),
}

/** Page position identifier used for cache keys and quota metering. */
public enum class SearchCachePage(public val wire: String) {
    FIRST("first"),
    NEXT("next"),
}

/**
 * Immutable input handed to [BorrowedPageCache.lookup] for a single borrowed page lookup.
 *
 * When [bypassCache] is `true`, the caller is explicitly requesting a fresh live borrowed page
 * rather than reusing cached content; implementations may contact a backend bypass endpoint to
 * obtain a one-time [SearchCacheFillReceipt] so the fresh page can backfill the cache, and
 * [BorrowedSession] enforces that no cached page is returned while bypassing.
 *
 * Non-`data` immutable class with [Builder] / [newBuilder] to preserve binary compatibility as
 * future cache metadata is introduced.
 */
public class CacheLookupRequest private constructor(
    public val requesterUid: Long,
    public val requestId: String?,
    public val source: BorrowSource,
    public val page: SearchCachePage,
    public val bypassCache: Boolean,
) {
    /** Creates a mutable [Builder] initialized with all fields of this request. */
    public fun newBuilder(): Builder = Builder()
        .requesterUid(requesterUid)
        .requestId(requestId)
        .source(source)
        .page(page)
        .bypassCache(bypassCache)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CacheLookupRequest) return false
        return requesterUid == other.requesterUid &&
            requestId == other.requestId &&
            source == other.source &&
            page == other.page &&
            bypassCache == other.bypassCache
    }

    override fun hashCode(): Int = Objects.hash(requesterUid, requestId, source, page, bypassCache)

    override fun toString(): String =
        "CacheLookupRequest(requesterUid=$requesterUid, requestId=$requestId, source=$source, page=$page, bypassCache=$bypassCache)"

    @Nana7miDsl
    public class Builder {
        public var requesterUid: Long = 0L
        public var requestId: String? = null
        public var source: BorrowSource? = null
        public var page: SearchCachePage = SearchCachePage.FIRST
        public var bypassCache: Boolean = false

        public fun requesterUid(uid: Long): Builder = apply { this.requesterUid = uid }
        public fun requestId(requestId: String?): Builder = apply { this.requestId = requestId }
        public fun source(source: BorrowSource): Builder = apply { this.source = source }
        public fun page(page: SearchCachePage): Builder = apply { this.page = page }
        public fun bypassCache(bypass: Boolean): Builder = apply { this.bypassCache = bypass }

        public fun build(): CacheLookupRequest = CacheLookupRequest(
            requesterUid = requesterUid,
            requestId = requestId,
            source = requireNotNull(source) { "source must be configured" },
            page = page,
            bypassCache = bypassCache,
        )
    }

    public companion object {
        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): CacheLookupRequest =
            Builder().apply(block).build()
    }
}

/**
 * Immutable input handed to [BorrowedPageCache.store] after a live borrowed page succeeds.
 *
 * [BorrowedSession] invokes [BorrowedPageCache.store] after `aroundBorrowedRequest` returns and
 * before `postProcess` runs, guaranteeing that [value] is the raw upstream page while any
 * request-completion telemetry recorded by `aroundBorrowedRequest` has already settled.
 *
 * Non-`data` immutable class with [Builder] / [newBuilder] for binary compatibility.
 */
public class CacheStoreRequest<out T : Any> private constructor(
    public val requesterUid: Long,
    public val requestId: String?,
    public val source: BorrowSource,
    public val page: SearchCachePage,
    public val bypassCache: Boolean,
    public val value: T,
) {
    /** Creates a mutable [Builder] initialized with all fields of this request. */
    public fun <R : Any> newBuilder(value: R): Builder<R> = Builder(value)
        .requesterUid(requesterUid)
        .requestId(requestId)
        .source(source)
        .page(page)
        .bypassCache(bypassCache)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CacheStoreRequest<*>) return false
        return requesterUid == other.requesterUid &&
            requestId == other.requestId &&
            source == other.source &&
            page == other.page &&
            bypassCache == other.bypassCache &&
            value == other.value
    }

    override fun hashCode(): Int = Objects.hash(requesterUid, requestId, source, page, bypassCache, value)

    override fun toString(): String =
        "CacheStoreRequest(requesterUid=$requesterUid, requestId=$requestId, source=$source, page=$page, bypassCache=$bypassCache)"

    @Nana7miDsl
    public class Builder<T : Any>(
        public var value: T,
    ) {
        public var requesterUid: Long = 0L
        public var requestId: String? = null
        public var source: BorrowSource? = null
        public var page: SearchCachePage = SearchCachePage.FIRST
        public var bypassCache: Boolean = false

        public fun requesterUid(uid: Long): Builder<T> = apply { this.requesterUid = uid }
        public fun requestId(requestId: String?): Builder<T> = apply { this.requestId = requestId }
        public fun source(source: BorrowSource): Builder<T> = apply { this.source = source }
        public fun page(page: SearchCachePage): Builder<T> = apply { this.page = page }
        public fun bypassCache(bypass: Boolean): Builder<T> = apply { this.bypassCache = bypass }

        public fun build(): CacheStoreRequest<T> = CacheStoreRequest(
            requesterUid = requesterUid,
            requestId = requestId,
            source = requireNotNull(source) { "source must be configured" },
            page = page,
            bypassCache = bypassCache,
            value = value,
        )
    }

    public companion object {
        @JvmStatic
        public fun <T : Any> builder(value: T): Builder<T> = Builder(value)

        public inline fun <T : Any> create(
            value: T,
            block: Builder<T>.() -> Unit,
        ): CacheStoreRequest<T> = Builder(value).apply(block).build()
    }
}

/**
 * Immutable one-time cache fill receipt issued by a cache miss or cache-bypass negotiation.
 *
 * Holding a [SearchCacheFillReceipt] on a single-use [BorrowedPageCache] instance binds each fill
 * token strictly to the exact page operation that received it, preventing concurrent lookups for
 * the same cache key from overwriting or consuming each other's receipts.
 *
 * [toString] redacts [token] so fill credentials can never accidentally leak into logs.
 */
public class SearchCacheFillReceipt private constructor(
    public val requesterUid: Long,
    public val token: String,
) {
    /** Returns `true` when [uid] is positive and matches [requesterUid]. */
    public fun matchesRequester(uid: Long): Boolean = uid > 0L && requesterUid == uid

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SearchCacheFillReceipt) return false
        return requesterUid == other.requesterUid && token == other.token
    }

    override fun hashCode(): Int = Objects.hash(requesterUid, token)

    override fun toString(): String =
        "SearchCacheFillReceipt(requesterUid=$requesterUid, token=<redacted>)"

    public companion object {
        @JvmStatic
        public fun of(requesterUid: Long, token: String): SearchCacheFillReceipt {
            require(requesterUid > 0L) { "requesterUid must be positive" }
            require(token.isNotBlank()) { "token must not be blank" }
            return SearchCacheFillReceipt(requesterUid, token)
        }

        @JvmStatic
        public fun ofOrNull(requesterUid: Long, token: String?): SearchCacheFillReceipt? {
            if (requesterUid <= 0L || token.isNullOrBlank()) return null
            return SearchCacheFillReceipt(requesterUid, token)
        }
    }
}

/**
 * Pure-JVM protocol rules for the cross-user borrowed-search L1 cache:
 *
 * - Canonical SHA-256 key derivation for first pages ([firstPageKey]) and pagination cursors
 *   ([nextPageKey]), shared byte-for-byte across clients so distinct apps reuse the same cache.
 * - Freshness tolerance tiers ([maxAgeMsFor]) derived from sort mode and date window.
 * - Security guard ([isSafePixivNextUrl] / [isSafeNextUrl]) rejecting untrusted `next_url` hosts
 *   before a borrowed account's `Authorization` header can ever be sent to them.
 */
public object SearchCacheProtocol {

    /** Canonical key version prefix; bump when canonicalization format changes to isolate old keys. */
    public const val KEY_VERSION: String = "v1"

    private const val HOUR_MS: Long = 3_600_000L
    private const val DAY_MS: Long = 24L * HOUR_MS

    /** Tight tolerance (30 minutes) for rapidly changing windows and date-sorted queries. */
    public const val MAX_AGE_FRESH_MS: Long = 30L * 60_000L

    /** Maximum tolerance (7 days) for stable/all-time popular rankings. */
    public const val MAX_AGE_STABLE_MS: Long = 7L * DAY_MS

    /** Default trusted upstream host for Pixiv app-api pagination cursors. */
    public const val DEFAULT_PIXIV_API_HOST: String = "app-api.pixiv.net"

    @JvmField
    public val DEFAULT_ALLOWED_NEXT_URL_HOSTS: Set<String> = setOf(DEFAULT_PIXIV_API_HOST)

    /**
     * Derives the canonical SHA-256 cache key for a first-page search request.
     *
     * Parameter order is preserved from [params]. Entries with `null` values are skipped because
     * omitted query parameters differ semantically from empty strings on Pixiv's search API.
     */
    @JvmStatic
    public fun firstPageKey(kind: SearchCacheKind, params: List<Pair<String, Any?>>): String {
        val canonical = buildString {
            append(KEY_VERSION).append('|').append(kind.wire).append('|').append(SearchCachePage.FIRST.wire)
            for ((name, value) in params) {
                if (value == null) continue
                append('|').append(name).append('=').append(encodeUtf8(value.toString()))
            }
        }
        return sha256Hex(canonical)
    }

    /**
     * Java-friendly overload accepting an ordered [Map] (for example [java.util.LinkedHashMap]).
     */
    @JvmStatic
    public fun firstPageKey(kind: SearchCacheKind, params: Map<String, Any?>): String {
        val canonical = buildString {
            append(KEY_VERSION).append('|').append(kind.wire).append('|').append(SearchCachePage.FIRST.wire)
            for ((name, value) in params) {
                if (value == null) continue
                append('|').append(name).append('=').append(encodeUtf8(value.toString()))
            }
        }
        return sha256Hex(canonical)
    }

    /** Derives the canonical SHA-256 cache key for a pagination cursor (`next_url`). */
    @JvmStatic
    public fun nextPageKey(kind: SearchCacheKind, nextUrl: String): String =
        sha256Hex("$KEY_VERSION|${kind.wire}|${SearchCachePage.NEXT.wire}|$nextUrl")

    /**
     * Computes how old a cached page may be for a search with [sortType] and resolved YYYY-MM-DD
     * [startDate]/[endDate] bounds (either `null` when unconstrained) relative to [today].
     *
     * Unparsable dates fail closed to [MAX_AGE_FRESH_MS].
     */
    @JvmStatic
    public fun maxAgeMsFor(
        sortType: String?,
        startDate: String?,
        endDate: String?,
        today: LocalDate,
    ): Long {
        val daysSinceEnd = if (endDate == null) 0L else daysBefore(endDate, today) ?: return MAX_AGE_FRESH_MS
        val popular = PixivSearchSorts.isPopularSort(sortType)
        if (!popular) {
            return if (endDate != null && daysSinceEnd > 7L) DAY_MS else MAX_AGE_FRESH_MS
        }
        if (startDate == null || daysSinceEnd >= 30L) return MAX_AGE_STABLE_MS
        val daysSinceStart = daysBefore(startDate, today) ?: return MAX_AGE_FRESH_MS
        return when {
            daysSinceStart <= 2L -> MAX_AGE_FRESH_MS
            daysSinceStart <= 8L -> 2L * HOUR_MS
            daysSinceStart <= 32L -> 12L * HOUR_MS
            daysSinceStart <= 366L -> DAY_MS
            else -> MAX_AGE_STABLE_MS
        }
    }

    /**
     * Validates a cached `next_url` before accepting the cached page.
     *
     * Because cached pages are shared across users and followed using a borrowed account's
     * `Authorization` header, any non-blank URL must strictly target `https://app-api.pixiv.net`
     * with no userinfo, fragment, or non-443 port.
     */
    @JvmStatic
    public fun isSafePixivNextUrl(raw: String?): Boolean =
        isSafeNextUrl(raw, DEFAULT_ALLOWED_NEXT_URL_HOSTS)

    /**
     * Validates a cached `next_url` against an explicit set of trusted HTTPS hostnames.
     * Blank or `null` values represent terminal pages and return `true`.
     */
    @JvmStatic
    public fun isSafeNextUrl(raw: String?, allowedHosts: Set<String>): Boolean {
        if (raw.isNullOrBlank()) return true
        if (allowedHosts.isEmpty()) return false
        return try {
            val uri = URI(raw)
            val host = uri.host ?: return false
            "https".equals(uri.scheme, ignoreCase = true) &&
                allowedHosts.any { allowed -> allowed.equals(host, ignoreCase = true) } &&
                uri.rawUserInfo == null &&
                uri.rawFragment == null &&
                (uri.port == -1 || uri.port == 443)
        } catch (_: Exception) {
            false
        }
    }

    private fun daysBefore(date: String, today: LocalDate): Long? = try {
        ChronoUnit.DAYS.between(LocalDate.parse(date), today)
    } catch (_: DateTimeParseException) {
        null
    }

    // Use the Charset-name overload for Android API 21+ compatibility (Charset overload is Java 10 / API 33).
    @Suppress("DEPRECATION")
    private fun encodeUtf8(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }
}

/**
 * Bounded, thread-safe in-memory store coordinating one-time cache fill receipts (`storeToken`)
 * handed out by a cache miss so only genuine misses can backfill a shared cache entry.
 *
 * Receipts are purely an optimization (never durable state): overflowing [maxPending] clears stale
 * abandoned receipts rather than bounding search correctness or growing memory unboundedly.
 */
public class SearchCacheFillReceiptStore @JvmOverloads public constructor(
    public val maxPending: Int = DEFAULT_MAX_PENDING,
) {
    init {
        require(maxPending > 0) { "maxPending must be positive" }
    }

    private data class FillKey(val uid: Long, val kind: SearchCacheKind, val key: String)

    private val lock: Any = Any()
    private val receipts: HashMap<FillKey, String> = HashMap()

    /** Current number of pending fill receipts held in memory. */
    public val size: Int
        get() = synchronized(lock) { receipts.size }

    /**
     * Removes any prior receipt for `(requesterUid, kind, key)`. Call before issuing a new lookup
     * so an abandoned older flow's receipt cannot outlive a fresh lookup.
     */
    public fun invalidate(requesterUid: Long, kind: SearchCacheKind, key: String) {
        if (requesterUid <= 0L || key.isBlank()) return
        synchronized(lock) {
            receipts.remove(FillKey(requesterUid, kind, key))
        }
    }

    /**
     * Records a one-time [storeToken] returned by a cache miss. Returns `true` when stored, or
     * `false` if any argument is invalid/blank.
     */
    public fun record(
        requesterUid: Long,
        kind: SearchCacheKind,
        key: String,
        storeToken: String?,
    ): Boolean {
        if (requesterUid <= 0L || key.isBlank() || storeToken.isNullOrBlank()) return false
        val fillKey = FillKey(requesterUid, kind, key)
        synchronized(lock) {
            if (receipts.size >= maxPending && !receipts.containsKey(fillKey)) {
                receipts.clear()
            }
            receipts[fillKey] = storeToken
        }
        return true
    }

    /** Atomically removes and returns the pending fill receipt, or `null` if none exists. */
    public fun consume(requesterUid: Long, kind: SearchCacheKind, key: String): String? {
        if (requesterUid <= 0L || key.isBlank()) return null
        return synchronized(lock) {
            receipts.remove(FillKey(requesterUid, kind, key))
        }
    }

    /** Clears all pending receipts. */
    public fun clear() {
        synchronized(lock) {
            receipts.clear()
        }
    }

    public companion object {
        public const val DEFAULT_MAX_PENDING: Int = 64
    }
}
