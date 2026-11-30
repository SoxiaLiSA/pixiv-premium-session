package ceui.pixiv.nana7mi.session

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BorrowedSessionFlowTest {

    private class OAuthExpiredException : RuntimeException("oauth expired")

    private fun buildEngine(
        borrowSource: BorrowSource = BorrowSource.SHAFT_GITHUB_RELEASE,
        clock: FakeSessionClock = FakeSessionClock(),
        reportStore: AccountReportStore<TestPayload> = FakeAccountReportStore(),
        observer: SessionObserver = SessionObserver.NO_OP,
        requestIds: List<String> = listOf("req-first", "req-next", "req-fresh"),
        dispatcher: AccountDispatcher<TestPayload>,
        refresher: AccountTokenRefresher = AccountTokenRefresher { _, _ ->
            TokenRefreshOutcome.Success(
                testRefreshedTokens("refreshed-at", "refreshed-rt", reportedUid = 102L, reportedIsPremium = true),
            )
        },
    ): Nana7miSessionEngine<TestPayload> {
        val idx = AtomicInteger(0)
        return Nana7miSessionEngine.create {
            this.borrowSource = borrowSource
            this.dispatcher = dispatcher
            this.tokenRefresher = refresher
            this.payloadUpdater = TestPayloadUpdater
            this.reportStore = reportStore
            this.authFailureClassifier = AuthFailureClassifier { it is OAuthExpiredException }
            this.retryPolicy = NetworkRetryPolicy.create { retryDelayMs = 0L }
            this.requestIdGenerator = RequestIdGenerator {
                requestIds.getOrElse(idx.getAndIncrement()) { "req-extra" }
            }
            this.clock = clock
            this.observer = observer
        }
    }

    @Test
    fun `first page cache hit sets CachedCursor, invokes hooks in order, and never dispatches`() = runTest {
        var dispatchCalls = 0
        val trace = mutableListOf<String>()
        val engine = buildEngine(
            dispatcher = { _ ->
                dispatchCalls++
                AcquireResult.NoAccount
            },
        )
        val session = engine.newSession()
        val pageCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String {
                trace.add("cache_lookup:${request.requesterUid}:${request.page.wire}:${request.requestId}")
                return "raw-cached"
            }

            override fun store(request: CacheStoreRequest<String>) {
                trace.add("unexpected_store")
            }
        }
        val flowHooks = object : FirstPageHooks {
            override fun onCacheHit(requestId: String?) {
                trace.add("on_cache_hit:$requestId")
            }

            override suspend fun <T : Any> aroundFlow(block: suspend () -> T): T {
                trace.add("flow_start")
                return block().also { trace.add("flow_end") }
            }

            override suspend fun <T : Any> aroundCacheHit(requestId: String?, block: suspend () -> T): T {
                trace.add("around_cache_hit:$requestId")
                return block()
            }
        }

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            serialStage = "illust_first"
            requestStage = "official_search"
            cache = pageCache
            hooks = flowHooks
            postProcess { "$it+viewer" }
            fallback { error("unexpected fallback") }
            request { error("unexpected live request") }
        }

        assertEquals("raw-cached+viewer", page)
        assertEquals(0, dispatchCalls)
        assertEquals(
            BorrowedSessionState.CachedCursor(paidRequestId = "req-first", requestIdRequired = true),
            session.state,
        )
        assertEquals(
            listOf(
                "cache_lookup:1:first:req-first",
                "on_cache_hit:req-first",
                "flow_start",
                "around_cache_hit:req-first",
                "flow_end",
            ),
            trace,
        )
    }

    @Test
    fun `first page cache miss borrows, stores raw page before postProcess, and reuses single requestId`() = runTest {
        val account = testBorrowedAccount(uid = 102L)
        val storedPages = mutableListOf<String>()
        val seenIds = mutableListOf<String?>()
        val engine = buildEngine(
            dispatcher = { req ->
                seenIds.add("dispatch:${req.requestId}:${req.source.id}")
                AcquireResult.Success(account)
            },
        )
        val session = engine.newSession()
        val pageCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String? {
                seenIds.add("lookup:${request.requesterUid}:${request.page.wire}:${request.requestId}:${request.source.id}")
                return null
            }

            override fun store(request: CacheStoreRequest<String>) {
                assertEquals(1L, request.requesterUid)
                assertEquals(SearchCachePage.FIRST, request.page)
                assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, request.source)
                storedPages.add(request.value)
            }
        }
        val flowHooks = object : FirstPageHooks {
            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T {
                seenIds.add("hook:$accountUid:$requestId")
                return block()
            }
        }

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            serialStage = "illust_first"
            requestStage = "official_search"
            cache = pageCache
            hooks = flowHooks
            postProcess { "$it+viewer" }
            fallback { error("unexpected fallback") }
            request { access -> "raw-from-${access.uid}" }
        }

        assertEquals("raw-from-102+viewer", page)
        assertEquals(listOf("raw-from-102"), storedPages)
        assertEquals(
            listOf(
                "lookup:1:first:req-first:shaft-github-release",
                "dispatch:req-first:shaft-github-release",
                "hook:102:req-first",
            ),
            seenIds,
        )
        assertEquals(BorrowedSessionState.Active(account), session.state)
    }

    @Test
    fun `first page borrow failure falls back with typed FallbackReason and keeps session Idle`() = runTest {
        val trace = mutableListOf<String>()
        val engine = buildEngine(dispatcher = { _ -> AcquireResult.NoAccount })
        val session = engine.newSession()
        val flowHooks = object : FirstPageHooks {
            override fun onFallback(reason: FallbackReason) {
                assertTrue(reason is FallbackReason.AcquireFailed)
                trace.add("on_fallback:${reason.code}")
            }

            override suspend fun <T : Any> aroundFallbackRequest(
                reason: FallbackReason,
                block: suspend () -> T,
            ): T {
                trace.add("around_fallback:${reason.code}")
                return block()
            }
        }

        val firstPage = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            hooks = flowHooks
            fallback { reason -> "preview:${reason.code}" }
            request { error("unexpected request") }
        }

        assertEquals("preview:no_account", firstPage)
        assertEquals(BorrowedSessionState.Idle, session.state)
        assertEquals(listOf("on_fallback:no_account", "around_fallback:no_account"), trace)

        val nextPage = session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            directRequest { "direct-next" }
            endPagination { error("should not end direct pagination") }
            request { error("should not use borrowed request") }
        }
        assertEquals("direct-next", nextPage)
    }

    @Test
    fun `first page renewal failure falls back with AccountUnavailable`() = runTest {
        val clock = FakeSessionClock(initialWallMs = 10_000L)
        val stale = testBorrowedAccount(uid = 102L, refreshToken = null, updatedAtMs = 0L, expiresAtMs = 0L)
        val engine = buildEngine(
            clock = clock,
            dispatcher = { _ -> AcquireResult.Success(stale) },
        )
        val session = engine.newSession()
        var capturedReason: FallbackReason? = null

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            fallback { reason ->
                capturedReason = reason
                "fallback:${reason.code}"
            }
            request { "unexpected" }
        }

        assertTrue(capturedReason is FallbackReason.AccountUnavailable)
        assertEquals("fallback:borrowed_refresh_failed", page)
        assertEquals(BorrowedSessionState.Lost, session.state)
    }

    @Test
    fun `pagination on CachedCursor hands off paid first requestId and retries 409 conflict`() = runTest {
        val seenDispatchIds = CopyOnWriteArrayList<String?>()
        val account = testBorrowedAccount(uid = 300L)
        val engine = buildEngine(
            requestIds = listOf("paid-first", "next-page-req", "fresh-after-409"),
            dispatcher = { req ->
                seenDispatchIds.add(req.requestId)
                if (seenDispatchIds.size == 1) AcquireResult.HttpFailure(409)
                else AcquireResult.Success(account)
            },
        )
        val session = engine.newSession()

        val firstCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String {
                assertEquals(1L, request.requesterUid)
                assertEquals(SearchCachePage.FIRST, request.page)
                return "cached-p1"
            }
            override fun store(request: CacheStoreRequest<String>) {}
        }
        val page1: String = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = firstCache
            fallback { error("unexpected") }
            request { error("unexpected") }
        }
        assertEquals("cached-p1", page1)
        assertTrue(session.isCursorFromCache)

        val nextStored = mutableListOf<String>()
        var hookEventId: String? = null
        val nextCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String? {
                assertEquals(1L, request.requesterUid)
                assertEquals(SearchCachePage.NEXT, request.page)
                assertEquals("next-page-req", request.requestId)
                return null
            }

            override fun store(request: CacheStoreRequest<String>) {
                assertEquals(1L, request.requesterUid)
                assertEquals(SearchCachePage.NEXT, request.page)
                nextStored.add(request.value)
            }
        }
        val nextHooks = object : NextPageHooks {
            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T {
                hookEventId = requestId
                return block()
            }
        }

        val page2 = session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = nextCache
            hooks = nextHooks
            directRequest { error("must never fall back to logged-in account") }
            endPagination { error("unexpected end: $it") }
            request { acc -> "p2-from-${acc.uid}" }
        }

        assertEquals("p2-from-300", page2)
        assertEquals(listOf("paid-first", "fresh-after-409"), seenDispatchIds)
        assertEquals("next-page-req", hookEventId)
        assertEquals(listOf("p2-from-300"), nextStored)
        assertEquals(BorrowedSessionState.Active(account), session.state)
    }

    @Test
    fun `pagination on Lost session ends immediately without touching cache, serial, or directRequest`() = runTest {
        val clock = FakeSessionClock(initialWallMs = 10_000L)
        val stale = testBorrowedAccount(uid = 102L, refreshToken = null, updatedAtMs = 0L, expiresAtMs = 0L)
        val engine = buildEngine(
            clock = clock,
            dispatcher = { _ -> AcquireResult.Success(stale) },
        )
        val session = engine.newSession()
        session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = false
            fallback { "fallback" }
            request { "unexpected" }
        }
        assertTrue(session.isLost)

        var endedReason: PaginationEndReason? = null
        val page = session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = false
            cache = object : BorrowedPageCache<String> {
                override suspend fun lookup(request: CacheLookupRequest): String = error("must not touch cache")
                override fun store(request: CacheStoreRequest<String>) {}
            }
            directRequest { error("must not call directRequest") }
            endPagination { reason ->
                endedReason = reason
                "empty-terminal"
            }
            request { error("must not call request") }
        }

        assertEquals("empty-terminal", page)
        assertEquals(PaginationEndReason.ALREADY_LOST, endedReason)
    }

    @Test
    fun `failed handoff on CachedCursor transitions session to Lost and ends pagination`() = runTest {
        val engine = buildEngine(dispatcher = { _ -> AcquireResult.NoAccount })
        val session = engine.newSession()
        session.markCursorFromCache(paidRequestId = "paid-1", requestIdRequired = true)

        var firstEnd: PaginationEndReason? = null
        val page2 = session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            directRequest { error("must never call directRequest") }
            endPagination { reason ->
                firstEnd = reason
                "ended"
            }
            request { error("unexpected") }
        }

        assertEquals("ended", page2)
        assertEquals(PaginationEndReason.RENEWAL_FAILED, firstEnd)
        assertTrue(session.isLost)

        var secondEnd: PaginationEndReason? = null
        session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            directRequest { error("must never call directRequest") }
            endPagination { reason ->
                secondEnd = reason
                "ended-again"
            }
            request { error("unexpected") }
        }
        assertEquals(PaginationEndReason.ALREADY_LOST, secondEnd)
    }

    @Test
    fun `legacy protocol passes null requestId everywhere`() = runTest {
        val account = testBorrowedAccount(uid = 102L)
        var lookupId: String? = "unset"
        var dispatchId: String? = "unset"
        val engine = buildEngine(
            dispatcher = { req ->
                dispatchId = req.requestId
                AcquireResult.Success(account)
            },
        )
        val session = engine.newSession()

        session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = false
            cache = object : BorrowedPageCache<String> {
                override suspend fun lookup(request: CacheLookupRequest): String? {
                    lookupId = request.requestId
                    return null
                }

                override fun store(request: CacheStoreRequest<String>) {}
            }
            fallback { "fb" }
            request { "ok" }
        }

        assertNull(lookupId)
        assertNull(dispatchId)
    }

    @Test
    fun `cache lookup and store exceptions are isolated and emit typed CacheOperationFailed events`() = runTest {
        val observer = RecordingSessionObserver()
        val account = testBorrowedAccount(uid = 102L)
        val engine = buildEngine(
            observer = observer,
            dispatcher = { _ -> AcquireResult.Success(account) },
        )
        val session = engine.newSession()
        val brokenCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String? =
                throw IllegalStateException("cache lookup exploded")

            override fun store(request: CacheStoreRequest<String>) {
                throw IllegalStateException("cache store exploded")
            }
        }

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = brokenCache
            postProcess { "$it+post" }
            fallback { error("cache failure must not prevent live borrow") }
            request { "live" }
        }

        assertEquals("live+post", page)
        val cacheErrors = observer.events.filterIsInstance<SessionEvent.CacheOperationFailed>()
        assertEquals(listOf(CacheOperation.LOOKUP, CacheOperation.STORE), cacheErrors.map { it.operation })
    }

    @Test
    fun `checked IOException from BorrowedPageCache lookup and store is isolated`() = runTest {
        val observer = RecordingSessionObserver()
        val account = testBorrowedAccount(uid = 102L)
        val engine = buildEngine(
            observer = observer,
            dispatcher = { _ -> AcquireResult.Success(account) },
        )
        val session = engine.newSession()
        val ioBrokenCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String? = throw IOException("cache network down")
            override fun store(request: CacheStoreRequest<String>) = throw IOException("cache disk full")
        }

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = ioBrokenCache
            fallback { error("cache IOException must not prevent live borrow") }
            request { "live-ok" }
        }

        assertEquals("live-ok", page)
        val cacheErrors = observer.events.filterIsInstance<SessionEvent.CacheOperationFailed>()
        assertEquals(listOf(CacheOperation.LOOKUP, CacheOperation.STORE), cacheErrors.map { it.operation })
    }

    @Test
    fun `closed engine and denied access policy skip cache lookup before falling back`() = runTest {
        var cacheLookups = 0
        val spyCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String {
                cacheLookups++
                return "should-not-hit"
            }

            override fun store(request: CacheStoreRequest<String>) {}
        }

        // 1) Denied access policy skips cache on first page
        val deniedEngine = Nana7miSessionEngine.create<TestPayload> {
            borrowSource = BorrowSource.SHAFT_GOOGLE_RELEASE
            dispatcher = AccountDispatcher { error("must not dispatch") }
            tokenRefresher = AccountTokenRefresher { _, _ -> error("must not refresh") }
            payloadUpdater = TestPayloadUpdater
            reportStore = FakeAccountReportStore()
            accessPolicy = SessionAccessPolicy.denied("disabled_for_lite")
        }
        val deniedPage = deniedEngine.newSession().executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = spyCache
            fallback { reason -> "fb:${reason.code}" }
            request { error("must not run") }
        }
        assertEquals("fb:disabled_for_lite", deniedPage)
        assertEquals(0, cacheLookups)

        // 2) Closed engine skips cache on first page and cached-cursor pagination
        val closableEngine = buildEngine(dispatcher = { _ -> error("must not dispatch") })
        val firstSession = closableEngine.newSession()
        val cachedSession = closableEngine.newSession().apply {
            markCursorFromCache(paidRequestId = "paid-1", requestIdRequired = true)
        }
        closableEngine.close()

        val closedFirst = firstSession.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = spyCache
            fallback { reason -> "fb:${reason.code}" }
            request { error("must not run") }
        }
        assertEquals("fb:session_engine_closed", closedFirst)
        assertEquals(0, cacheLookups)

        var endedReason: PaginationEndReason? = null
        val closedNext = cachedSession.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = spyCache
            directRequest { error("must not call direct") }
            endPagination { reason ->
                endedReason = reason
                "ended"
            }
            request { error("must not run") }
        }
        assertEquals("ended", closedNext)
        assertEquals(PaginationEndReason.RENEWAL_FAILED, endedReason)
        assertEquals(0, cacheLookups)
    }

    @Test
    fun `first page fallback releases serial permit before running slow own-account fallback`() = runBlocking {
        val fallbackEntered = CountDownLatch(1)
        val allowFallbackFinish = CountDownLatch(1)
        val account = testBorrowedAccount(uid = 200L)
        val dispatchCount = AtomicInteger(0)
        val engine = buildEngine(
            dispatcher = { _ ->
                if (dispatchCount.incrementAndGet() == 1) AcquireResult.NoAccount
                else AcquireResult.Success(account)
            },
        )

        val firstJob = async(Dispatchers.IO) {
            engine.newSession().executeFirstPage {
                requesterUid = 1L
                idempotencyEnabled = true
                fallback {
                    fallbackEntered.countDown()
                    allowFallbackFinish.await(2, TimeUnit.SECONDS)
                    "slow-fallback"
                }
                request { error("unexpected") }
            }
        }

        assertTrue(fallbackEntered.await(1, TimeUnit.SECONDS))

        // While firstJob is blocked inside fallback, secondJob must still acquire the serial permit.
        val secondPage = withTimeout(1_000L) {
            engine.newSession().executeFirstPage {
                requesterUid = 1L
                idempotencyEnabled = true
                fallback { error("unexpected") }
                request { "second-borrowed" }
            }
        }
        assertEquals("second-borrowed", secondPage)

        allowFallbackFinish.countDown()
        assertEquals("slow-fallback", withTimeout(1_000L) { firstJob.await() })
    }

    @Test
    fun `idempotent cache lookup retries one transient IO failure using engine retryExecutor`() = runTest {
        val observer = RecordingSessionObserver()
        var lookupAttempts = 0
        val engine = buildEngine(
            observer = observer,
            dispatcher = { error("must not dispatch after retried cache hit") },
        )
        val flakyCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String {
                lookupAttempts++
                if (lookupAttempts == 1) throw IOException("transient reset")
                return "cached-after-retry"
            }

            override fun store(request: CacheStoreRequest<String>) {}
        }

        val page = engine.newSession().executeFirstPage {
            requesterUid = 99L
            idempotencyEnabled = true
            requestStage = "official_search"
            cache = flakyCache
            fallback { error("unexpected fallback") }
            request { error("unexpected live request") }
        }

        assertEquals("cached-after-retry", page)
        assertEquals(2, lookupAttempts)
        val retries = observer.events.filterIsInstance<SessionEvent.RetryScheduled>()
        assertEquals(1, retries.size)
        assertEquals("official_search_cache_lookup", retries.single().stage)
    }

    @Test
    fun `legacy cache lookup with null requestId never retries transient IO failure`() = runTest {
        val observer = RecordingSessionObserver()
        val account = testBorrowedAccount(uid = 102L)
        var lookupAttempts = 0
        val engine = buildEngine(
            observer = observer,
            dispatcher = { _ -> AcquireResult.Success(account) },
        )
        val flakyCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String? {
                lookupAttempts++
                throw IOException("transient reset")
            }

            override fun store(request: CacheStoreRequest<String>) {}
        }

        val page = engine.newSession().executeFirstPage {
            requesterUid = 99L
            idempotencyEnabled = false
            requestStage = "official_search"
            cache = flakyCache
            fallback { error("unexpected fallback") }
            request { "live-after-miss" }
        }

        assertEquals("live-after-miss", page)
        assertEquals(1, lookupAttempts)
        assertTrue(observer.events.filterIsInstance<SessionEvent.RetryScheduled>().isEmpty())
    }

    @Test
    fun `first page bypassCache calls lookup for receipt, discards any cached page, borrows live, and stores after aroundBorrowedRequest`() = runTest {
        val account = testBorrowedAccount(uid = 102L)
        val trace = mutableListOf<String>()
        val engine = buildEngine(
            requestIds = listOf("req-bypass-1"),
            dispatcher = { req ->
                trace.add("dispatch:${req.requestId}")
                AcquireResult.Success(account)
            },
        )
        val session = engine.newSession()
        val pageCache = object : BorrowedPageCache<StringBuilder> {
            override suspend fun lookup(request: CacheLookupRequest): StringBuilder {
                trace.add("lookup:bypass=${request.bypassCache}:id=${request.requestId}:page=${request.page.wire}")
                // Even if an implementation mistakenly returns a cached page, bypass must ignore it.
                return StringBuilder("stale-cached")
            }

            override fun store(request: CacheStoreRequest<StringBuilder>) {
                trace.add(
                    "store:bypass=${request.bypassCache}:id=${request.requestId}:page=${request.page.wire}:val=${request.value}",
                )
            }
        }
        val flowHooks = object : FirstPageHooks {
            override fun onCacheHit(requestId: String?) {
                trace.add("unexpected_on_cache_hit")
            }

            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T {
                trace.add("around_start:$accountUid:$requestId")
                val result = block()
                trace.add("around_success_telemetry:$requestId")
                return result
            }

            override fun onBorrowedPageResult(fromCache: Boolean) {
                trace.add("origin:fromCache=$fromCache")
            }
        }

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            bypassCache = true
            cache = pageCache
            hooks = flowHooks
            postProcess { raw ->
                trace.add("post_process:$raw")
                // Mutate in place to verify store already saw the untouched raw response.
                raw.append("+viewer")
            }
            fallback { error("unexpected fallback") }
            request { access ->
                trace.add("request:${access.uid}")
                StringBuilder("raw-live")
            }
        }

        assertEquals("raw-live+viewer", page.toString())
        assertEquals(BorrowedSessionState.Active(account), session.state)
        assertEquals(
            listOf(
                "lookup:bypass=true:id=req-bypass-1:page=first",
                "dispatch:req-bypass-1",
                "around_start:102:req-bypass-1",
                "request:102",
                "around_success_telemetry:req-bypass-1",
                "store:bypass=true:id=req-bypass-1:page=first:val=raw-live",
                "post_process:raw-live",
                "origin:fromCache=false",
            ),
            trace,
        )
    }

    @Test
    fun `bypassCache with null requestId skips cache lookup completely and borrows live`() = runTest {
        val account = testBorrowedAccount(uid = 102L)
        var lookupCalls = 0
        var storedBypass = false
        var storedRequestId: String? = "unset"
        val engine = buildEngine(dispatcher = { _ -> AcquireResult.Success(account) })
        val session = engine.newSession()

        val page = session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = false
            bypassCache = true
            cache = object : BorrowedPageCache<String> {
                override suspend fun lookup(request: CacheLookupRequest): String? {
                    lookupCalls++
                    return "should-never-be-called"
                }

                override fun store(request: CacheStoreRequest<String>) {
                    storedBypass = request.bypassCache
                    storedRequestId = request.requestId
                }
            }
            fallback { error("unexpected fallback") }
            request { "live" }
        }

        assertEquals("live", page)
        assertEquals(0, lookupCalls)
        assertTrue(storedBypass)
        assertNull(storedRequestId)
    }

    @Test
    fun `next page bypassCache completes aroundBorrowedRequest before cache store and reports live origin`() = runTest {
        val account = testBorrowedAccount(uid = 200L)
        val trace = mutableListOf<String>()
        val engine = buildEngine(
            requestIds = listOf("req-p1", "req-p2"),
            dispatcher = { _ -> AcquireResult.Success(account) },
        )
        val session = engine.newSession()

        // Establish an Active session on page 1.
        session.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            fallback { error("unexpected") }
            request { "p1" }
        }

        var telemetryConfirmed = false
        val nextCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String {
                trace.add("next_lookup:bypass=${request.bypassCache}:id=${request.requestId}")
                return "stale-next-cached"
            }

            override fun store(request: CacheStoreRequest<String>) {
                // Core 3.1.0 guarantee: aroundBorrowedRequest has already recorded telemetry.
                assertTrue("telemetry must be settled before store runs", telemetryConfirmed)
                trace.add("next_store:bypass=${request.bypassCache}:id=${request.requestId}:val=${request.value}")
            }
        }
        val nextHooks = object : NextPageHooks {
            override suspend fun <T : Any> aroundBorrowedRequest(
                accountUid: Long,
                requestId: String?,
                block: suspend () -> T,
            ): T {
                trace.add("next_around_start:$accountUid:$requestId")
                val result = block()
                telemetryConfirmed = true
                trace.add("next_around_telemetry_ready:$requestId")
                return result
            }

            override fun onBorrowedPageResult(fromCache: Boolean) {
                trace.add("next_origin:fromCache=$fromCache")
            }
        }

        val page2 = session.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            bypassCache = true
            cache = nextCache
            hooks = nextHooks
            postProcess { "$it+viewer" }
            directRequest { error("unexpected direct") }
            endPagination { error("unexpected end") }
            request {
                trace.add("next_request")
                "raw-p2"
            }
        }

        assertEquals("raw-p2+viewer", page2)
        assertEquals(
            listOf(
                "next_lookup:bypass=true:id=req-p2",
                "next_around_start:200:req-p2",
                "next_request",
                "next_around_telemetry_ready:req-p2",
                "next_store:bypass=true:id=req-p2:val=raw-p2",
                "next_origin:fromCache=false",
            ),
            trace,
        )
    }

    @Test
    fun `onBorrowedPageResult reports cache hits and stays silent on fallback, direct, and ended pagination`() = runTest {
        val origins = mutableListOf<String>()
        val engine = buildEngine(dispatcher = { _ -> AcquireResult.NoAccount })

        // 1) Cache hit on first page and next page -> both report fromCache=true
        val cachedSession = engine.newSession()
        val hitCache = object : BorrowedPageCache<String> {
            override suspend fun lookup(request: CacheLookupRequest): String = "cached-${request.page.wire}"
            override fun store(request: CacheStoreRequest<String>) {}
        }
        cachedSession.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = hitCache
            hooks = object : FirstPageHooks {
                override fun onBorrowedPageResult(fromCache: Boolean) {
                    origins.add("first:$fromCache")
                }
            }
            fallback { error("unexpected") }
            request { error("unexpected") }
        }
        cachedSession.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            cache = hitCache
            hooks = object : NextPageHooks {
                override fun onBorrowedPageResult(fromCache: Boolean) {
                    origins.add("next:$fromCache")
                }
            }
            directRequest { error("unexpected") }
            endPagination { error("unexpected") }
            request { error("unexpected") }
        }
        assertEquals(listOf("first:true", "next:true"), origins)

        // 2) Fallback first page + Idle direct next page -> never calls onBorrowedPageResult
        origins.clear()
        val fallbackSession = engine.newSession()
        fallbackSession.executeFirstPage {
            requesterUid = 1L
            idempotencyEnabled = true
            hooks = object : FirstPageHooks {
                override fun onBorrowedPageResult(fromCache: Boolean) {
                    origins.add("unexpected-first:$fromCache")
                }
            }
            fallback { "preview" }
            request { error("unexpected") }
        }
        fallbackSession.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            hooks = object : NextPageHooks {
                override fun onBorrowedPageResult(fromCache: Boolean) {
                    origins.add("unexpected-next:$fromCache")
                }
            }
            directRequest { "direct-p2" }
            endPagination { error("unexpected") }
            request { error("unexpected") }
        }
        assertTrue(origins.isEmpty())

        // 3) CachedCursor handoff failure -> endPagination, never calls onBorrowedPageResult
        cachedSession.executeNextPage {
            requesterUid = 1L
            idempotencyEnabled = true
            hooks = object : NextPageHooks {
                override fun onBorrowedPageResult(fromCache: Boolean) {
                    origins.add("unexpected-ended:$fromCache")
                }
            }
            directRequest { error("unexpected") }
            endPagination { "ended" }
            request { error("unexpected") }
        }
        assertTrue(origins.isEmpty())
    }
}
