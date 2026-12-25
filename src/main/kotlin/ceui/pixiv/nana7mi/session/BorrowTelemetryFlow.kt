package ceui.pixiv.nana7mi.session

import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Flow- and request-level telemetry tracker for a single user search session.
 *
 * Mirrors Pixiv-Shaft's `Nana7miSearchTelemetry.Flow` lifecycle:
 * - First page emits `flow_started`, one or more `request` events (cache hit, borrowed upstream,
 *   and/or fallback preview), and a single `flow_terminal` with wall-free monotonic duration.
 * - Subsequent pagination pages emit request-level `request` events sharing the same [flowId].
 * - Telemetry never throws and never alters the outcome or exception of the wrapped search request.
 */
public class BorrowTelemetryFlow internal constructor(
    public val flowId: String,
    public val requesterUid: Long,
    public val contentType: SearchCacheKind,
    public val query: String,
    initialRoute: BorrowTelemetryRoute,
    initialReason: String?,
    private val appVersion: String,
    private val appChannel: String,
    private val borrowSource: BorrowSource,
    private val clock: SessionClock,
    private val errorClassifier: BorrowTelemetryErrorClassifier,
    private val sink: (BorrowTelemetryEvent) -> Unit,
) {
    private val started: AtomicBoolean = AtomicBoolean(false)
    private val terminal: AtomicBoolean = AtomicBoolean(false)

    @Volatile
    private var startedAtMonoNanos: Long = 0L

    @Volatile
    private var currentRoute: BorrowTelemetryRoute = initialRoute

    @Volatile
    private var currentReason: String? = initialReason?.take(BorrowTelemetryEvent.LABEL_MAX_CHARS)

    @Volatile
    private var currentBorrowedUid: Long? = null

    /** Snapshot of the flow's active route. */
    public val route: BorrowTelemetryRoute
        get() = currentRoute

    /** Snapshot of the flow's active fallback/direct reason, if any. */
    public val reason: String?
        get() = currentReason

    /** Snapshot of the borrowed Pixiv account UID currently associated with this flow, if any. */
    public val borrowedUid: Long?
        get() = currentBorrowedUid

    /** Records the borrowed account UID acquired for this search flow. */
    public fun onBorrowed(uid: Long) {
        if (uid > 0L) currentBorrowedUid = uid
    }

    /** Transitions this flow to the fallback preview route with a stable [reason] code. */
    public fun onFallback(reason: String) {
        currentRoute = BorrowTelemetryRoute.PREVIEW_FALLBACK
        currentReason = reason.take(BorrowTelemetryEvent.LABEL_MAX_CHARS)
    }

    /** Transitions this flow to the shared search cache hit route (clearing borrowed UID). */
    public fun onCacheHit() {
        currentRoute = BorrowTelemetryRoute.CACHE_HIT
        currentReason = null
        currentBorrowedUid = null
    }

    /**
     * Wraps a single page request and records exactly one `request` telemetry event:
     * `success`, `failure`, or `cancelled`.
     */
    public suspend fun <T : Any> track(
        page: SearchCachePage,
        route: BorrowTelemetryRoute = currentRoute,
        borrowedUid: Long? = currentBorrowedUid,
        reason: String? = if (route == currentRoute) currentReason else null,
        eventId: String? = null,
        block: suspend () -> T,
    ): T {
        val result = try {
            block()
        } catch (ce: CancellationException) {
            emit(
                eventType = BorrowTelemetryEventType.REQUEST,
                page = page,
                route = route,
                outcome = BorrowTelemetryOutcome.CANCELLED,
                flowOutcome = null,
                borrowedUid = borrowedUid,
                reason = "disposed",
                error = null,
                durationMs = null,
                requestEventId = eventId,
            )
            throw ce
        } catch (error: Throwable) {
            emit(
                eventType = BorrowTelemetryEventType.REQUEST,
                page = page,
                route = route,
                outcome = BorrowTelemetryOutcome.FAILURE,
                flowOutcome = null,
                borrowedUid = borrowedUid,
                reason = reason,
                error = error,
                durationMs = null,
                requestEventId = eventId,
            )
            throw error
        }
        emit(
            eventType = BorrowTelemetryEventType.REQUEST,
            page = page,
            route = route,
            outcome = BorrowTelemetryOutcome.SUCCESS,
            flowOutcome = null,
            borrowedUid = borrowedUid,
            reason = reason,
            error = null,
            durationMs = null,
            requestEventId = eventId,
        )
        return result
    }

    /**
     * Wraps the complete first-page flow: emits `flow_started` once before [block] and
     * `flow_terminal` once on completion, failure, or cancellation.
     */
    public suspend fun <T : Any> observeFirst(block: suspend () -> T): T {
        if (started.compareAndSet(false, true)) {
            startedAtMonoNanos = clock.monotonicNanos()
            emit(
                eventType = BorrowTelemetryEventType.FLOW_STARTED,
                page = SearchCachePage.FIRST,
                route = currentRoute,
                outcome = BorrowTelemetryOutcome.STARTED,
                flowOutcome = null,
                borrowedUid = currentBorrowedUid,
                reason = currentReason,
                error = null,
                durationMs = null,
            )
        }
        val result = try {
            block()
        } catch (ce: CancellationException) {
            finish(BorrowTelemetryFlowOutcome.CANCELLED, BorrowTelemetryOutcome.CANCELLED, null)
            throw ce
        } catch (error: Throwable) {
            finish(BorrowTelemetryFlowOutcome.TOTAL_FAILURE, BorrowTelemetryOutcome.FAILURE, error)
            throw error
        }
        finish(successOutcome(), BorrowTelemetryOutcome.SUCCESS, null)
        return result
    }

    /**
     * Returns [FirstPageHooks] bridging [BorrowedSession.executeFirstPage] into this flow,
     * optionally delegating every callback to [delegate].
     */
    @JvmOverloads
    public fun firstPageHooks(delegate: FirstPageHooks = FirstPageHooks.NONE): FirstPageHooks =
        object : FirstPageHooks {
            override suspend fun <T : Any> aroundFlow(block: suspend () -> T): T =
                observeFirst { delegate.aroundFlow(block) }

            override fun onCacheHit(requestId: String?) {
                this@BorrowTelemetryFlow.onCacheHit()
                delegate.onCacheHit(requestId)
            }

            override suspend fun <T : Any> aroundCacheHit(
                requestId: String?,
                block: suspend () -> T,
            ): T = track(
                page = SearchCachePage.FIRST,
                route = BorrowTelemetryRoute.CACHE_HIT,
                borrowedUid = null,
                reason = null,
                eventId = requestId,
            ) {
                delegate.aroundCacheHit(requestId, block)
            }

            override fun onAccountBorrowed(accountUid: Long) {
                this@BorrowTelemetryFlow.onBorrowed(accountUid)
                delegate.onAccountBorrowed(accountUid)
            }

            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T = track(
                page = SearchCachePage.FIRST,
                route = BorrowTelemetryRoute.BORROWED_OFFICIAL,
                borrowedUid = accountUid,
                reason = null,
                eventId = requestId,
            ) {
                delegate.aroundBorrowedRequest(accountUid, requestId, block)
            }

            override fun onBorrowedPageResult(fromCache: Boolean) {
                delegate.onBorrowedPageResult(fromCache)
            }

            override fun onFallback(reason: FallbackReason) {
                this@BorrowTelemetryFlow.onFallback(reason.code)
                delegate.onFallback(reason)
            }

            override suspend fun <T : Any> aroundFallbackRequest(
                reason: FallbackReason,
                block: suspend () -> T,
            ): T = track(
                page = SearchCachePage.FIRST,
                route = currentRoute,
                borrowedUid = currentBorrowedUid,
                reason = currentReason,
            ) {
                delegate.aroundFallbackRequest(reason, block)
            }
        }

    /**
     * Returns [NextPageHooks] bridging [BorrowedSession.executeNextPage] into this flow,
     * optionally delegating every callback to [delegate].
     */
    @JvmOverloads
    public fun nextPageHooks(delegate: NextPageHooks = NextPageHooks.NONE): NextPageHooks =
        object : NextPageHooks {
            override suspend fun <T : Any> aroundDirectRequest(block: suspend () -> T): T =
                track(page = SearchCachePage.NEXT) {
                    delegate.aroundDirectRequest(block)
                }

            override suspend fun <T : Any> aroundCacheHit(
                requestId: String?,
                block: suspend () -> T,
            ): T = track(
                page = SearchCachePage.NEXT,
                route = BorrowTelemetryRoute.CACHE_HIT,
                borrowedUid = null,
                reason = null,
                eventId = requestId,
            ) {
                delegate.aroundCacheHit(requestId, block)
            }

            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T = track(
                page = SearchCachePage.NEXT,
                route = BorrowTelemetryRoute.BORROWED_OFFICIAL,
                borrowedUid = accountUid,
                reason = null,
                eventId = requestId,
            ) {
                delegate.aroundBorrowedRequest(accountUid, requestId, block)
            }

            override fun onBorrowedPageResult(fromCache: Boolean) {
                delegate.onBorrowedPageResult(fromCache)
            }
        }

    private fun successOutcome(): BorrowTelemetryFlowOutcome = when (currentRoute) {
        BorrowTelemetryRoute.BORROWED_OFFICIAL -> BorrowTelemetryFlowOutcome.OFFICIAL_SUCCESS
        BorrowTelemetryRoute.PREVIEW_DIRECT -> BorrowTelemetryFlowOutcome.PREVIEW_SUCCESS
        BorrowTelemetryRoute.PREVIEW_FALLBACK -> BorrowTelemetryFlowOutcome.FALLBACK_SUCCESS
        BorrowTelemetryRoute.CACHE_HIT -> BorrowTelemetryFlowOutcome.CACHE_SUCCESS
    }

    private fun finish(
        flowOutcome: BorrowTelemetryFlowOutcome,
        outcome: BorrowTelemetryOutcome,
        error: Throwable?,
    ) {
        if (!terminal.compareAndSet(false, true)) return
        val elapsed = (clock.monotonicNanos() - startedAtMonoNanos).coerceAtLeast(0L) / 1_000_000L
        emit(
            eventType = BorrowTelemetryEventType.FLOW_TERMINAL,
            page = SearchCachePage.FIRST,
            route = currentRoute,
            outcome = outcome,
            flowOutcome = flowOutcome,
            borrowedUid = currentBorrowedUid,
            reason = currentReason,
            error = error,
            durationMs = elapsed,
        )
    }

    private fun emit(
        eventType: BorrowTelemetryEventType,
        page: SearchCachePage,
        route: BorrowTelemetryRoute,
        outcome: BorrowTelemetryOutcome,
        flowOutcome: BorrowTelemetryFlowOutcome?,
        borrowedUid: Long?,
        reason: String?,
        error: Throwable?,
        durationMs: Long?,
        requestEventId: String? = null,
    ) {
        try {
            val errorInfo = error?.let { errorClassifier.classify(it) }
            val effectiveReason = reason ?: errorInfo?.defaultReason
            val eventId = BorrowTelemetryEvent.normalizeEventId(requestEventId)
            val sanitizedBorrowedUid = if (route == BorrowTelemetryRoute.CACHE_HIT) null else borrowedUid
            val event = BorrowTelemetryEvent.createValidated(
                eventId = eventId,
                flowId = flowId,
                eventType = eventType,
                occurredAt = clock.wallTimeMillis(),
                requesterUid = requesterUid,
                borrowedUid = sanitizedBorrowedUid,
                query = query,
                contentType = contentType,
                page = page,
                route = route,
                outcome = outcome,
                flowOutcome = flowOutcome,
                reason = effectiveReason,
                errorType = errorInfo?.errorType,
                httpStatus = errorInfo?.httpStatus,
                durationMs = durationMs,
                appVersion = appVersion,
                appChannel = appChannel,
                borrowSource = borrowSource,
            ) ?: return
            sink(event)
        } catch (_: Exception) {
            // Observability must never alter search execution or mask search failures.
        }
    }

    internal companion object {
        fun newFlowId(): String = UUID.randomUUID().toString().lowercase(Locale.US)
    }
}

/** Null-safe helper returning [delegate] when this flow is `null`. */
public fun BorrowTelemetryFlow?.firstPageHooks(
    delegate: FirstPageHooks = FirstPageHooks.NONE,
): FirstPageHooks = this?.firstPageHooks(delegate) ?: delegate

/** Null-safe helper returning [delegate] when this flow is `null`. */
public fun BorrowTelemetryFlow?.nextPageHooks(
    delegate: NextPageHooks = NextPageHooks.NONE,
): NextPageHooks = this?.nextPageHooks(delegate) ?: delegate

/** Null-safe helper running [block] directly when this flow is `null`. */
public suspend fun <T : Any> BorrowTelemetryFlow?.observeFirstOrRun(
    block: suspend () -> T,
): T = if (this == null) block() else observeFirst(block)

/** Null-safe helper running [block] directly when this flow is `null`. */
public suspend fun <T : Any> BorrowTelemetryFlow?.trackOrRun(
    page: SearchCachePage,
    block: suspend () -> T,
): T = if (this == null) block() else track(page = page, block = block)
