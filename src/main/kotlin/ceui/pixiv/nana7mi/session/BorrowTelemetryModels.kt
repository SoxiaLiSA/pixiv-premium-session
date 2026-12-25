package ceui.pixiv.nana7mi.session

import java.util.Locale
import java.util.Objects
import java.util.UUID

/**
 * Search execution route reported to PixShaft borrow telemetry.
 *
 * Mirrors the server's `nana7mi-telemetry-shared.js` `ROUTES` contract for third-party clients.
 */
public enum class BorrowTelemetryRoute(public val wire: String) {
    /** Official Pixiv search using a borrowed Premium session. */
    BORROWED_OFFICIAL("borrowed_official"),

    /** Direct popular-preview search when borrowing was bypassed before dispatch. */
    PREVIEW_DIRECT("preview_direct"),

    /** Fallback popular-preview search after a borrowed session could not be acquired or renewed. */
    PREVIEW_FALLBACK("preview_fallback"),

    /** Shared L1 search cache hit served without contacting Pixiv. */
    CACHE_HIT("cache_hit"),
}

/** Event granularity emitted during a search flow. */
public enum class BorrowTelemetryEventType(public val wire: String) {
    REQUEST("request"),
    FLOW_STARTED("flow_started"),
    FLOW_TERMINAL("flow_terminal"),
}

/** Per-event execution outcome. */
public enum class BorrowTelemetryOutcome(public val wire: String) {
    STARTED("started"),
    SUCCESS("success"),
    FAILURE("failure"),
    CANCELLED("cancelled"),
}

/** Terminal flow outcome emitted on [BorrowTelemetryEventType.FLOW_TERMINAL]. */
public enum class BorrowTelemetryFlowOutcome(public val wire: String) {
    OFFICIAL_SUCCESS("official_success"),
    PREVIEW_SUCCESS("preview_success"),
    FALLBACK_SUCCESS("fallback_success"),
    CACHE_SUCCESS("cache_success"),
    TOTAL_FAILURE("total_failure"),
    CANCELLED("cancelled"),
}

/**
 * Structured error metadata extracted from a failed search or fallback request.
 *
 * All labels are stable, obfuscation-safe wire values rather than exception class names.
 */
public class BorrowTelemetryErrorInfo private constructor(
    public val errorType: String,
    public val httpStatus: Int?,
    public val defaultReason: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BorrowTelemetryErrorInfo) return false
        return errorType == other.errorType &&
            httpStatus == other.httpStatus &&
            defaultReason == other.defaultReason
    }

    override fun hashCode(): Int = Objects.hash(errorType, httpStatus, defaultReason)

    override fun toString(): String =
        "BorrowTelemetryErrorInfo(errorType=$errorType, httpStatus=$httpStatus, defaultReason=$defaultReason)"

    public companion object {
        @JvmStatic
        public fun of(
            errorType: String,
            httpStatus: Int? = null,
            defaultReason: String = "unexpected_failure",
        ): BorrowTelemetryErrorInfo = BorrowTelemetryErrorInfo(
            errorType = errorType,
            httpStatus = httpStatus?.takeIf { it in 100..599 },
            defaultReason = defaultReason,
        )
    }
}

private val KNOWN_DECODE_EXCEPTION_NAMES: Set<String> = setOf(
    "com.google.gson.JsonParseException",
    "com.google.gson.JsonSyntaxException",
    "com.google.gson.stream.MalformedJsonException",
    "kotlinx.serialization.SerializationException",
    "com.squareup.moshi.JsonDataException",
    "com.squareup.moshi.JsonEncodingException",
    "org.json.JSONException",
    "ceui.pixiv.nana7mi.session.internal.JsonParseException",
)

/**
 * Classifies upstream request failures into stable, R8-safe telemetry error labels and HTTP codes.
 */
public fun interface BorrowTelemetryErrorClassifier {
    public fun classify(error: Throwable): BorrowTelemetryErrorInfo

    public companion object {
        /** Default classifier recognizing transport failures and common JSON parse exceptions. */
        @JvmField
        public val DEFAULT: BorrowTelemetryErrorClassifier = create()

        /**
         * Creates a classifier that inspects the full cause chain for:
         * 1. HTTP status via [httpStatus] (e.g. Retrofit `HttpException` or custom OkHttp exception);
         * 2. JSON decode errors via [isDecodeFailure];
         * 3. Transport failures via [transportClassifier];
         * 4. Fallback `"unexpected"` / `"unexpected_failure"`.
         */
        @JvmStatic
        @JvmOverloads
        public fun create(
            httpStatus: (Throwable) -> Int? = { null },
            transportClassifier: TransportFailureClassifier = TransportFailureClassifier.DEFAULT,
            isDecodeFailure: (Throwable) -> Boolean = ::isKnownDecodeException,
        ): BorrowTelemetryErrorClassifier = BorrowTelemetryErrorClassifier { error ->
            val causes = generateSequence(error) { current ->
                current.cause?.takeUnless { it === current }
            }.toList()
            val status = causes.firstNotNullOfOrNull { cause ->
                httpStatus(cause)?.takeIf { it in 100..599 }
            }
            if (status != null) {
                BorrowTelemetryErrorInfo.of(
                    errorType = "http",
                    httpStatus = status,
                    defaultReason = "http_$status",
                )
            } else if (causes.any(isDecodeFailure)) {
                BorrowTelemetryErrorInfo.of(
                    errorType = "decode_json",
                    httpStatus = null,
                    defaultReason = "invalid_response",
                )
            } else {
                val transport = transportClassifier.classify(error)
                if (transport != null) {
                    BorrowTelemetryErrorInfo.of(
                        errorType = transport.wire,
                        httpStatus = null,
                        defaultReason = "network_failure",
                    )
                } else {
                    BorrowTelemetryErrorInfo.of(
                        errorType = "unexpected",
                        httpStatus = null,
                        defaultReason = "unexpected_failure",
                    )
                }
            }
        }

        private fun isKnownDecodeException(cause: Throwable): Boolean {
            var cls: Class<*>? = cause.javaClass
            while (cls != null && cls != Any::class.java) {
                if (cls.name in KNOWN_DECODE_EXCEPTION_NAMES) return true
                cls = cls.superclass
            }
            return false
        }
    }
}

/**
 * Immutable batching, persistence, and retry configuration for [PixShaftBorrowClient] telemetry.
 */
public class BorrowTelemetryPolicy private constructor(
    public val flushIntervalMs: Long,
    public val flushThresholdEvents: Int,
    public val maxBatchEvents: Int,
    public val maxStoredEvents: Int,
    public val retryDelayMs: Long,
    public val logoutFlushTimeoutMs: Long,
) {
    public fun newBuilder(): Builder = Builder()
        .flushIntervalMs(flushIntervalMs)
        .flushThresholdEvents(flushThresholdEvents)
        .maxBatchEvents(maxBatchEvents)
        .maxStoredEvents(maxStoredEvents)
        .retryDelayMs(retryDelayMs)
        .logoutFlushTimeoutMs(logoutFlushTimeoutMs)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BorrowTelemetryPolicy) return false
        return flushIntervalMs == other.flushIntervalMs &&
            flushThresholdEvents == other.flushThresholdEvents &&
            maxBatchEvents == other.maxBatchEvents &&
            maxStoredEvents == other.maxStoredEvents &&
            retryDelayMs == other.retryDelayMs &&
            logoutFlushTimeoutMs == other.logoutFlushTimeoutMs
    }

    override fun hashCode(): Int = Objects.hash(
        flushIntervalMs,
        flushThresholdEvents,
        maxBatchEvents,
        maxStoredEvents,
        retryDelayMs,
        logoutFlushTimeoutMs,
    )

    override fun toString(): String =
        "BorrowTelemetryPolicy(flushIntervalMs=$flushIntervalMs, flushThresholdEvents=$flushThresholdEvents, " +
            "maxBatchEvents=$maxBatchEvents, maxStoredEvents=$maxStoredEvents, " +
            "retryDelayMs=$retryDelayMs, logoutFlushTimeoutMs=$logoutFlushTimeoutMs)"

    @Nana7miDsl
    public class Builder {
        public var flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS
        public var flushThresholdEvents: Int = DEFAULT_FLUSH_THRESHOLD_EVENTS
        public var maxBatchEvents: Int = DEFAULT_MAX_BATCH_EVENTS
        public var maxStoredEvents: Int = DEFAULT_MAX_STORED_EVENTS
        public var retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS
        public var logoutFlushTimeoutMs: Long = DEFAULT_LOGOUT_FLUSH_TIMEOUT_MS

        public fun flushIntervalMs(ms: Long): Builder = apply { this.flushIntervalMs = ms }
        public fun flushThresholdEvents(count: Int): Builder = apply { this.flushThresholdEvents = count }
        public fun maxBatchEvents(count: Int): Builder = apply { this.maxBatchEvents = count }
        public fun maxStoredEvents(count: Int): Builder = apply { this.maxStoredEvents = count }
        public fun retryDelayMs(ms: Long): Builder = apply { this.retryDelayMs = ms }
        public fun logoutFlushTimeoutMs(ms: Long): Builder = apply { this.logoutFlushTimeoutMs = ms }

        public fun build(): BorrowTelemetryPolicy {
            require(flushIntervalMs >= 0L) { "flushIntervalMs must be non-negative" }
            require(flushThresholdEvents >= 1) { "flushThresholdEvents must be >= 1" }
            require(maxBatchEvents in 1..SERVER_MAX_BATCH_EVENTS) {
                "maxBatchEvents must be in 1..$SERVER_MAX_BATCH_EVENTS"
            }
            require(maxStoredEvents >= maxBatchEvents) {
                "maxStoredEvents ($maxStoredEvents) must be >= maxBatchEvents ($maxBatchEvents)"
            }
            require(retryDelayMs >= 0L) { "retryDelayMs must be non-negative" }
            require(logoutFlushTimeoutMs >= 0L) { "logoutFlushTimeoutMs must be non-negative" }
            return BorrowTelemetryPolicy(
                flushIntervalMs = flushIntervalMs,
                flushThresholdEvents = flushThresholdEvents,
                maxBatchEvents = maxBatchEvents,
                maxStoredEvents = maxStoredEvents,
                retryDelayMs = retryDelayMs,
                logoutFlushTimeoutMs = logoutFlushTimeoutMs,
            )
        }
    }

    public companion object {
        public const val SERVER_MAX_BATCH_EVENTS: Int = 50
        public const val DEFAULT_FLUSH_INTERVAL_MS: Long = 30_000L
        public const val DEFAULT_FLUSH_THRESHOLD_EVENTS: Int = 20
        public const val DEFAULT_MAX_BATCH_EVENTS: Int = 50
        public const val DEFAULT_MAX_STORED_EVENTS: Int = 500
        public const val DEFAULT_RETRY_DELAY_MS: Long = 60_000L
        public const val DEFAULT_LOGOUT_FLUSH_TIMEOUT_MS: Long = 2_000L

        @JvmField
        public val DEFAULT: BorrowTelemetryPolicy = Builder().build()

        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): BorrowTelemetryPolicy =
            Builder().apply(block).build()
    }
}

/**
 * Immutable telemetry event matching PixShaft's `/v1/account/nana7mi/telemetry/batch` wire schema.
 *
 * Contains no response payloads, result counts, or session credentials.
 */
public class BorrowTelemetryEvent private constructor(
    public val eventId: String,
    public val flowId: String,
    public val eventType: String,
    public val occurredAt: Long,
    public val requesterUid: Long,
    public val borrowedUid: Long?,
    public val query: String,
    public val contentType: String,
    public val page: String,
    public val route: String,
    public val outcome: String,
    public val flowOutcome: String?,
    public val reason: String?,
    public val errorType: String?,
    public val httpStatus: Int?,
    public val durationMs: Long?,
    public val appVersion: String,
    public val appChannel: String,
    public val borrowSource: String?,
    public val borrowApp: String?,
) {
    /** Serializes this event into the exact JSON field map accepted by PixShaft's batch endpoint. */
    public fun toWireMap(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>(20)
        map["eventId"] = eventId
        map["flowId"] = flowId
        map["eventType"] = eventType
        map["occurredAt"] = occurredAt
        map["requesterUid"] = requesterUid
        map["borrowedUid"] = borrowedUid
        map["query"] = query
        map["contentType"] = contentType
        map["page"] = page
        map["route"] = route
        map["outcome"] = outcome
        map["flowOutcome"] = flowOutcome
        map["reason"] = reason
        map["errorType"] = errorType
        map["httpStatus"] = httpStatus
        map["durationMs"] = durationMs
        map["appVersion"] = appVersion
        map["appChannel"] = appChannel
        if (borrowSource != null) {
            map["borrowSource"] = borrowSource
            if (borrowApp != null) map["borrowApp"] = borrowApp
        }
        return map
    }

    /** Validates every field and state combination against PixShaft's strict wire rules. */
    public fun isValid(): Boolean =
        UUID_REGEX.matches(eventId) &&
            UUID_REGEX.matches(flowId) &&
            occurredAt > 0L &&
            requesterUid > 0L &&
            (borrowedUid == null || borrowedUid > 0L) &&
            query.length <= QUERY_MAX_CHARS &&
            contentType in VALID_CONTENT_TYPES &&
            page in VALID_PAGES &&
            route in VALID_ROUTES &&
            eventType in VALID_EVENT_TYPES &&
            outcome in VALID_OUTCOMES &&
            (flowOutcome == null || flowOutcome in VALID_FLOW_OUTCOMES) &&
            (reason == null || reason.length <= LABEL_MAX_CHARS) &&
            (errorType == null || errorType.length <= LABEL_MAX_CHARS) &&
            (httpStatus == null || httpStatus in 100..599) &&
            (durationMs == null || durationMs in 0L..MAX_DURATION_MS) &&
            appVersion.isNotBlank() && appVersion.length <= VERSION_MAX_CHARS &&
            appChannel.isNotBlank() && appChannel.length <= VERSION_MAX_CHARS &&
            (borrowSource == null || (borrowSource.isNotBlank() && borrowSource.length <= BORROW_SOURCE_MAX_CHARS)) &&
            (borrowApp == null || (borrowSource != null && borrowApp.isNotBlank() && borrowApp.length <= BORROW_SOURCE_MAX_CHARS)) &&
            isValidCombination()

    private fun isValidCombination(): Boolean {
        if (route == BorrowTelemetryRoute.CACHE_HIT.wire && borrowedUid != null) return false
        return when (eventType) {
            BorrowTelemetryEventType.REQUEST.wire ->
                outcome != BorrowTelemetryOutcome.STARTED.wire &&
                    flowOutcome == null &&
                    durationMs == null &&
                    (route != BorrowTelemetryRoute.BORROWED_OFFICIAL.wire || borrowedUid != null)
            BorrowTelemetryEventType.FLOW_STARTED.wire ->
                outcome == BorrowTelemetryOutcome.STARTED.wire &&
                    flowOutcome == null &&
                    durationMs == null
            BorrowTelemetryEventType.FLOW_TERMINAL.wire -> {
                if (flowOutcome == null || durationMs == null) return false
                when (flowOutcome) {
                    BorrowTelemetryFlowOutcome.CANCELLED.wire -> outcome == BorrowTelemetryOutcome.CANCELLED.wire
                    BorrowTelemetryFlowOutcome.TOTAL_FAILURE.wire -> outcome == BorrowTelemetryOutcome.FAILURE.wire
                    BorrowTelemetryFlowOutcome.OFFICIAL_SUCCESS.wire ->
                        outcome == BorrowTelemetryOutcome.SUCCESS.wire &&
                            route == BorrowTelemetryRoute.BORROWED_OFFICIAL.wire &&
                            borrowedUid != null
                    BorrowTelemetryFlowOutcome.PREVIEW_SUCCESS.wire ->
                        outcome == BorrowTelemetryOutcome.SUCCESS.wire &&
                            route == BorrowTelemetryRoute.PREVIEW_DIRECT.wire
                    BorrowTelemetryFlowOutcome.FALLBACK_SUCCESS.wire ->
                        outcome == BorrowTelemetryOutcome.SUCCESS.wire &&
                            route == BorrowTelemetryRoute.PREVIEW_FALLBACK.wire
                    BorrowTelemetryFlowOutcome.CACHE_SUCCESS.wire ->
                        outcome == BorrowTelemetryOutcome.SUCCESS.wire &&
                            route == BorrowTelemetryRoute.CACHE_HIT.wire
                    else -> false
                }
            }
            else -> false
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BorrowTelemetryEvent) return false
        return eventId == other.eventId &&
            flowId == other.flowId &&
            eventType == other.eventType &&
            occurredAt == other.occurredAt &&
            requesterUid == other.requesterUid &&
            borrowedUid == other.borrowedUid &&
            query == other.query &&
            contentType == other.contentType &&
            page == other.page &&
            route == other.route &&
            outcome == other.outcome &&
            flowOutcome == other.flowOutcome &&
            reason == other.reason &&
            errorType == other.errorType &&
            httpStatus == other.httpStatus &&
            durationMs == other.durationMs &&
            appVersion == other.appVersion &&
            appChannel == other.appChannel &&
            borrowSource == other.borrowSource &&
            borrowApp == other.borrowApp
    }

    override fun hashCode(): Int = Objects.hash(
        eventId,
        flowId,
        eventType,
        occurredAt,
        requesterUid,
        borrowedUid,
        query,
        contentType,
        page,
        route,
        outcome,
        flowOutcome,
        reason,
        errorType,
        httpStatus,
        durationMs,
        appVersion,
        appChannel,
        borrowSource,
        borrowApp,
    )

    override fun toString(): String =
        "BorrowTelemetryEvent(eventId=$eventId, flowId=$flowId, eventType=$eventType, " +
            "requesterUid=$requesterUid, borrowedUid=$borrowedUid, contentType=$contentType, " +
            "page=$page, route=$route, outcome=$outcome, flowOutcome=$flowOutcome, " +
            "reason=$reason, errorType=$errorType, httpStatus=$httpStatus, durationMs=$durationMs)"

    public companion object {
        public const val QUERY_MAX_CHARS: Int = 1_000
        public const val LABEL_MAX_CHARS: Int = 100
        public const val VERSION_MAX_CHARS: Int = 50
        public const val BORROW_SOURCE_MAX_CHARS: Int = 64
        public const val MAX_DURATION_MS: Long = 24L * 60L * 60L * 1_000L

        internal val UUID_REGEX: Regex = Regex(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
            RegexOption.IGNORE_CASE,
        )

        private val VALID_CONTENT_TYPES: Set<String> = SearchCacheKind.entries.mapTo(hashSetOf()) { it.wire }
        private val VALID_PAGES: Set<String> = SearchCachePage.entries.mapTo(hashSetOf()) { it.wire }
        private val VALID_ROUTES: Set<String> = BorrowTelemetryRoute.entries.mapTo(hashSetOf()) { it.wire }
        private val VALID_EVENT_TYPES: Set<String> = BorrowTelemetryEventType.entries.mapTo(hashSetOf()) { it.wire }
        private val VALID_OUTCOMES: Set<String> = BorrowTelemetryOutcome.entries.mapTo(hashSetOf()) { it.wire }
        private val VALID_FLOW_OUTCOMES: Set<String> = BorrowTelemetryFlowOutcome.entries.mapTo(hashSetOf()) { it.wire }

        internal fun normalizeEventId(candidate: String?): String {
            val trimmed = candidate?.trim()
            return if (trimmed != null && UUID_REGEX.matches(trimmed)) {
                trimmed.lowercase(Locale.US)
            } else {
                UUID.randomUUID().toString().lowercase(Locale.US)
            }
        }

        internal fun createValidated(
            eventId: String,
            flowId: String,
            eventType: BorrowTelemetryEventType,
            occurredAt: Long,
            requesterUid: Long,
            borrowedUid: Long?,
            query: String,
            contentType: SearchCacheKind,
            page: SearchCachePage,
            route: BorrowTelemetryRoute,
            outcome: BorrowTelemetryOutcome,
            flowOutcome: BorrowTelemetryFlowOutcome?,
            reason: String?,
            errorType: String?,
            httpStatus: Int?,
            durationMs: Long?,
            appVersion: String,
            appChannel: String,
            borrowSource: BorrowSource,
        ): BorrowTelemetryEvent? {
            val event = BorrowTelemetryEvent(
                eventId = normalizeEventId(eventId),
                flowId = normalizeEventId(flowId),
                eventType = eventType.wire,
                occurredAt = occurredAt,
                requesterUid = requesterUid,
                borrowedUid = borrowedUid?.takeIf { it > 0L },
                query = query.take(QUERY_MAX_CHARS),
                contentType = contentType.wire,
                page = page.wire,
                route = route.wire,
                outcome = outcome.wire,
                flowOutcome = flowOutcome?.wire,
                reason = reason?.take(LABEL_MAX_CHARS),
                errorType = errorType?.take(LABEL_MAX_CHARS),
                httpStatus = httpStatus?.takeIf { it in 100..599 },
                durationMs = durationMs?.coerceIn(0L, MAX_DURATION_MS),
                appVersion = appVersion.trim().ifEmpty { "unknown" }.take(VERSION_MAX_CHARS),
                appChannel = appChannel.trim().ifEmpty { "default" }.take(VERSION_MAX_CHARS),
                borrowSource = borrowSource.id,
                borrowApp = borrowSource.app,
            )
            return event.takeIf { it.isValid() }
        }

        /** Reconstructs and validates an event from a deserialized JSON map, or `null` if invalid. */
        @JvmStatic
        public fun fromWireMap(map: Map<String, Any?>): BorrowTelemetryEvent? {
            val eventId = (map["eventId"] as? String)?.trim()?.lowercase(Locale.US) ?: return null
            val flowId = (map["flowId"] as? String)?.trim()?.lowercase(Locale.US) ?: return null
            val eventType = map["eventType"] as? String ?: return null
            val occurredAt = asLong(map["occurredAt"]) ?: return null
            val requesterUid = asLong(map["requesterUid"]) ?: return null
            val borrowedUid = if (map["borrowedUid"] == null) null else (asLong(map["borrowedUid"]) ?: return null)
            val query = map["query"] as? String ?: return null
            val contentType = map["contentType"] as? String ?: return null
            val page = map["page"] as? String ?: return null
            val route = map["route"] as? String ?: return null
            val outcome = map["outcome"] as? String ?: return null
            val flowOutcome = if (map["flowOutcome"] == null) null else (map["flowOutcome"] as? String ?: return null)
            val reason = if (map["reason"] == null) null else (map["reason"] as? String ?: return null)
            val errorType = if (map["errorType"] == null) null else (map["errorType"] as? String ?: return null)
            val httpStatus = if (map["httpStatus"] == null) null else (asInt(map["httpStatus"]) ?: return null)
            val durationMs = if (map["durationMs"] == null) null else (asLong(map["durationMs"]) ?: return null)
            val appVersion = map["appVersion"] as? String ?: return null
            val appChannel = map["appChannel"] as? String ?: return null
            val borrowSource = if (map["borrowSource"] == null) null else (map["borrowSource"] as? String ?: return null)
            val borrowApp = if (map["borrowApp"] == null) null else (map["borrowApp"] as? String ?: return null)

            val event = BorrowTelemetryEvent(
                eventId = eventId,
                flowId = flowId,
                eventType = eventType,
                occurredAt = occurredAt,
                requesterUid = requesterUid,
                borrowedUid = borrowedUid,
                query = query,
                contentType = contentType,
                page = page,
                route = route,
                outcome = outcome,
                flowOutcome = flowOutcome,
                reason = reason,
                errorType = errorType,
                httpStatus = httpStatus,
                durationMs = durationMs,
                appVersion = appVersion,
                appChannel = appChannel,
                borrowSource = borrowSource,
                borrowApp = borrowApp,
            )
            return event.takeIf { it.isValid() }
        }

        private fun asLong(value: Any?): Long? = when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> if (value.isFinite() && value == value.toLong().toDouble()) value.toLong() else null
            is Number -> value.toLong()
            else -> null
        }

        private fun asInt(value: Any?): Int? {
            val l = asLong(value) ?: return null
            return if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else null
        }
    }
}
