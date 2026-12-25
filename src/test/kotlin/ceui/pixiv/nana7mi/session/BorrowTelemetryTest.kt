package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.CryptoCompat
import ceui.pixiv.nana7mi.session.internal.JsonParseException
import ceui.pixiv.nana7mi.session.internal.MinimalJson
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BorrowTelemetryTest {

    private class FakeHttpException(val code: Int) : IOException("HTTP $code")

    private class AdjustableClock(
        wall: Long = 1_700_000_000_000L,
        mono: Long = 10_000L,
    ) : SessionClock {
        val wallMs = AtomicLong(wall)
        val monoMs = AtomicLong(mono)
        override fun wallTimeMillis(): Long = wallMs.get()
        override fun monotonicNanos(): Long = monoMs.get() * 1_000_000L
    }

    @Test
    fun errorClassifierExtractsHttpDecodeTransportAndUnexpectedLabels() {
        val classifier = BorrowTelemetryErrorClassifier.create(
            httpStatus = { (it as? FakeHttpException)?.code },
        )

        val wrappedHttp = classifier.classify(RuntimeException("outer", FakeHttpException(429)))
        assertEquals("http", wrappedHttp.errorType)
        assertEquals(429, wrappedHttp.httpStatus)
        assertEquals("http_429", wrappedHttp.defaultReason)

        val decode = classifier.classify(JsonParseException("bad json"))
        assertEquals("decode_json", decode.errorType)
        assertNull(decode.httpStatus)
        assertEquals("invalid_response", decode.defaultReason)

        val timeout = classifier.classify(SocketTimeoutException("timed out"))
        assertEquals("network_timeout", timeout.errorType)
        assertEquals("network_failure", timeout.defaultReason)

        val dns = classifier.classify(UnknownHostException("no host"))
        assertEquals("network_dns", dns.errorType)
        assertEquals("network_failure", dns.defaultReason)

        val tls = classifier.classify(SSLException("handshake"))
        assertEquals("network_tls", tls.errorType)

        val other = classifier.classify(IllegalStateException("boom"))
        assertEquals("unexpected", other.errorType)
        assertEquals("unexpected_failure", other.defaultReason)
    }

    @Test
    fun eventValidationMatchesServerWireRulesAndRoundTrips() {
        val source = BorrowSource.variant("pexiov", "release")
        val valid = BorrowTelemetryEvent.createValidated(
            eventId = "55555555-5555-4555-8555-555555555501",
            flowId = "55555555-5555-4555-8555-555555555502",
            eventType = BorrowTelemetryEventType.REQUEST,
            occurredAt = 1_700_000_000_000L,
            requesterUid = 42L,
            borrowedUid = 1001L,
            query = "a".repeat(1_500),
            contentType = SearchCacheKind.ILLUST,
            page = SearchCachePage.NEXT,
            route = BorrowTelemetryRoute.BORROWED_OFFICIAL,
            outcome = BorrowTelemetryOutcome.SUCCESS,
            flowOutcome = null,
            reason = null,
            errorType = null,
            httpStatus = null,
            durationMs = null,
            appVersion = "1.6.128",
            appChannel = "release",
            borrowSource = source,
        )
        assertNotNull(valid)
        assertEquals(1_000, valid!!.query.length)

        val json = MinimalJson.encode(valid.toWireMap())
        val parsed = BorrowTelemetryEvent.fromWireMap(MinimalJson.parseObject(json))
        assertEquals(valid, parsed)

        // cache_hit with non-null borrowedUid must be rejected
        assertNull(
            BorrowTelemetryEvent.createValidated(
                eventId = "55555555-5555-4555-8555-555555555503",
                flowId = "55555555-5555-4555-8555-555555555502",
                eventType = BorrowTelemetryEventType.REQUEST,
                occurredAt = 1_700_000_000_000L,
                requesterUid = 42L,
                borrowedUid = 1001L,
                query = "miku",
                contentType = SearchCacheKind.ILLUST,
                page = SearchCachePage.FIRST,
                route = BorrowTelemetryRoute.CACHE_HIT,
                outcome = BorrowTelemetryOutcome.SUCCESS,
                flowOutcome = null,
                reason = null,
                errorType = null,
                httpStatus = null,
                durationMs = null,
                appVersion = "1.6.128",
                appChannel = "release",
                borrowSource = source,
            ),
        )

        // borrowed_official request without borrowedUid must be rejected
        assertNull(
            BorrowTelemetryEvent.createValidated(
                eventId = "55555555-5555-4555-8555-555555555504",
                flowId = "55555555-5555-4555-8555-555555555502",
                eventType = BorrowTelemetryEventType.REQUEST,
                occurredAt = 1_700_000_000_000L,
                requesterUid = 42L,
                borrowedUid = null,
                query = "miku",
                contentType = SearchCacheKind.ILLUST,
                page = SearchCachePage.FIRST,
                route = BorrowTelemetryRoute.BORROWED_OFFICIAL,
                outcome = BorrowTelemetryOutcome.SUCCESS,
                flowOutcome = null,
                reason = null,
                errorType = null,
                httpStatus = null,
                durationMs = null,
                appVersion = "1.6.128",
                appChannel = "release",
                borrowSource = source,
            ),
        )
    }

    @Test
    fun endToEndTelemetryCoversLiveBorrowCacheHitFallbackNextPagePersistenceAndLogoutFlush() = runBlocking {
        val tempDir = Files.createTempDirectory("pixshaft-telemetry-e2e-").toFile()
        val receivedBatches = CopyOnWriteArrayList<Map<String, Any?>>()
        val receivedHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val telemetryHttpStatus = AtomicInteger(200)
        val dispatchBehavior = AtomicInteger(0) // 0=ok, 1=429
        val logoutSeenAtBatchCount = AtomicInteger(-1)
        val clock = AdjustableClock()

        val expectedBasic = "Basic " + CryptoCompat.encodeBase64("ps_tel_client:tel-secret-0123456789".toByteArray(Charsets.UTF_8))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1/borrow/session") { exchange ->
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                assertEquals(expectedBasic, exchange.requestHeaders.getFirst("Authorization"))
                val uid = MinimalJson.asLong(MinimalJson.parseObject(raw)["uid"])!!
                val now = clock.wallTimeMillis()
                respond(
                    exchange,
                    201,
                    """{
                        "token_type":"Bearer",
                        "access_token":"ps_borrow_at_brw_uid$uid.sig",
                        "expires_in":600,
                        "access_expires_at":${now + 600_000L},
                        "refresh_token":"ps_borrow_rt_brw_uid$uid.sig",
                        "refresh_expires_in":2592000,
                        "refresh_expires_at":${now + 2_592_000_000L},
                        "uid":$uid,
                        "scope":"nana7mi:borrow",
                        "app":"pexiov"
                    }""".trimIndent(),
                )
            }
            server.createContext("/v1/borrow/logout") { exchange ->
                logoutSeenAtBatchCount.set(receivedBatches.size)
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            server.createContext("/v1/account/nana7mi") { exchange ->
                val path = exchange.requestURI.path
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                when (path) {
                    "/v1/account/nana7mi" -> {
                        if (dispatchBehavior.get() == 1) {
                            respond(exchange, 429, """{"error":"rate_limited","scope":"uid_5h","retryAfterSeconds":60}""")
                        } else {
                            val now = clock.wallTimeMillis()
                            respond(
                                exchange,
                                200,
                                """{
                                    "uid":1001,
                                    "updatedAt":$now,
                                    "expiresAt":${now + 3_300_000L},
                                    "expired":false,
                                    "account":{
                                        "access_token":"pixiv-at-1001",
                                        "refresh_token":"pixiv-rt-1001",
                                        "expires_in":3600,
                                        "token_type":"bearer",
                                        "user":{"id":1001,"is_premium":true}
                                    }
                                }""".trimIndent(),
                            )
                        }
                    }
                    "/v1/account/nana7mi/search-cache/lookup" -> {
                        val obj = MinimalJson.parseObject(raw)
                        if (obj["key"] == "cache-hit-key") {
                            respond(exchange, 200, """{"hit":true,"page":{"items":["p1"]},"storedAt":1000,"ageMs":10}""")
                        } else {
                            respond(exchange, 200, """{"hit":false}""")
                        }
                    }
                    "/v1/account/nana7mi/telemetry/batch" -> {
                        val status = telemetryHttpStatus.get()
                        if (status == 429) {
                            exchange.responseHeaders.add("Retry-After", "2")
                            respond(exchange, 429, """{"error":"rate_limited"}""")
                        } else if (status != 200) {
                            respond(exchange, status, """{"error":"boom"}""")
                        } else {
                            val parsed = MinimalJson.parseObject(raw)
                            receivedBatches.add(parsed)
                            receivedHeaders.add(
                                mapOf(
                                    "auth" to exchange.requestHeaders.getFirst("Authorization").orEmpty(),
                                    "source" to exchange.requestHeaders.getFirst(BorrowSource.HEADER_SOURCE).orEmpty(),
                                    "app" to exchange.requestHeaders.getFirst(BorrowSource.HEADER_APP).orEmpty(),
                                ),
                            )
                            val count = MinimalJson.asList(parsed["events"])?.size ?: 0
                            respond(exchange, 200, """{"ok":true,"accepted":$count,"stored":$count,"duplicate":0,"rejected":0}""")
                        }
                    }
                    else -> respond(exchange, 404, """{"error":"not_found"}""")
                }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}/"

            fun buildClient(): PixShaftBorrowClient = PixShaftBorrowClient.create {
                clientId = "ps_tel_client"
                clientSecret = "tel-secret-0123456789"
                borrowSource = BorrowSource.variant("pexiov", "release")
                this.baseUrl = baseUrl
                storageDirectory = tempDir
                this.clock = clock
                appVersion = "1.6.128"
                telemetryErrorClassifier = BorrowTelemetryErrorClassifier.create(
                    httpStatus = { (it as? FakeHttpException)?.code },
                )
                telemetryPolicy = BorrowTelemetryPolicy.create {
                    flushIntervalMs = 60_000L
                    flushThresholdEvents = 50
                    retryDelayMs = 1_000L
                }
            }

            val client = buildClient()
            try {
                // 1) Live first page + live next page (same flowId, next page billed as borrowed_official)
                val s1 = client.newSession()
                val f1 = client.beginTelemetryFlow(42L, SearchCacheKind.ILLUST, "miku")!!
                val p1 = s1.executeFirstPage<PixShaftAccountPayload, String> {
                    requesterUid(42L)
                    hooks(f1.firstPageHooks())
                    request {
                        clock.monoMs.addAndGet(150L)
                        "first-ok"
                    }
                    fallback { "fallback" }
                }
                assertEquals("first-ok", p1)

                val p2 = s1.executeNextPage<PixShaftAccountPayload, String> {
                    requesterUid(42L)
                    hooks(f1.nextPageHooks())
                    directRequest { "direct" }
                    endPagination { "end" }
                    request { "next-ok" }
                }
                assertEquals("next-ok", p2)

                // 2) First-page cache hit -> deferred CachedCursor live next page
                val s2 = client.newSession()
                val f2 = client.beginTelemetryFlow(42L, SearchCacheKind.ILLUST, "gura")!!
                val c1 = s2.executeFirstPage<PixShaftAccountPayload, String> {
                    requesterUid(42L)
                    cache(client.searchCache(SearchCacheKind.ILLUST, "cache-hit-key", 60_000L) { it })
                    hooks(f2.firstPageHooks())
                    request { "live-first" }
                    fallback { "fallback" }
                }
                assertTrue(c1.contains("p1"))
                val c2 = s2.executeNextPage<PixShaftAccountPayload, String> {
                    requesterUid(42L)
                    cache(client.searchCache(SearchCacheKind.ILLUST, "miss-next-key", 60_000L) { it })
                    hooks(f2.nextPageHooks())
                    directRequest { "direct" }
                    endPagination { "end" }
                    request { "deferred-next" }
                }
                assertEquals("deferred-next", c2)

                // 3) Fallback preview after 429 acquire failure
                dispatchBehavior.set(1)
                val s3 = client.newSession()
                val f3 = client.beginTelemetryFlow(42L, SearchCacheKind.NOVEL, "reimu")!!
                val fb = s3.executeFirstPage<PixShaftAccountPayload, String> {
                    requesterUid(42L)
                    hooks(f3.firstPageHooks())
                    request { "never" }
                    fallback { "preview-30" }
                }
                assertEquals("preview-30", fb)
                dispatchBehavior.set(0)

                // Flush all 3 flows cleanly
                val delivered = client.flushTelemetry()
                // f1: flow_started + first req + flow_terminal + next req = 4
                // f2: flow_started + cache first req + flow_terminal + deferred next req = 4
                // f3: flow_started + fallback req + flow_terminal = 3
                assertEquals(11, delivered)
                assertEquals(1, receivedBatches.size)
                assertEquals("pexiov-release", receivedHeaders[0]["source"])
                assertEquals("pexiov", receivedHeaders[0]["app"])
                assertEquals("Bearer ps_borrow_at_brw_uid42.sig", receivedHeaders[0]["auth"])

                val allEvents = MinimalJson.asList(receivedBatches[0]["events"])!!
                    .map { MinimalJson.asObject(it)!! }
                assertEquals(11, allEvents.size)

                // Check f1 events
                val f1Events = allEvents.filter { it["flowId"] == f1.flowId }
                assertEquals(4, f1Events.size)
                assertEquals("flow_started", f1Events[0]["eventType"])
                assertEquals("request", f1Events[1]["eventType"])
                assertEquals("first", f1Events[1]["page"])
                assertEquals("borrowed_official", f1Events[1]["route"])
                assertEquals(1001L, MinimalJson.asLong(f1Events[1]["borrowedUid"]))
                assertEquals("flow_terminal", f1Events[2]["eventType"])
                assertEquals("official_success", f1Events[2]["flowOutcome"])
                assertEquals(150L, MinimalJson.asLong(f1Events[2]["durationMs"]))
                assertEquals("request", f1Events[3]["eventType"])
                assertEquals("next", f1Events[3]["page"])
                assertEquals("borrowed_official", f1Events[3]["route"])
                assertEquals(1001L, MinimalJson.asLong(f1Events[3]["borrowedUid"]))
                assertEquals("1.6.128", f1Events[3]["appVersion"])
                assertEquals("release", f1Events[3]["appChannel"])

                // Check f2 events (cache hit first page + deferred live next page)
                val f2Events = allEvents.filter { it["flowId"] == f2.flowId }
                assertEquals(4, f2Events.size)
                assertEquals("cache_hit", f2Events[0]["route"])
                assertNull(f2Events[0]["borrowedUid"])
                assertEquals("cache_hit", f2Events[1]["route"])
                assertNull(f2Events[1]["borrowedUid"])
                assertEquals("cache_success", f2Events[2]["flowOutcome"])
                assertEquals("next", f2Events[3]["page"])
                assertEquals("borrowed_official", f2Events[3]["route"])
                assertEquals(1001L, MinimalJson.asLong(f2Events[3]["borrowedUid"]))

                // Check f3 events (fallback preview)
                val f3Events = allEvents.filter { it["flowId"] == f3.flowId }
                assertEquals(3, f3Events.size)
                assertEquals("preview_fallback", f3Events[1]["route"])
                assertEquals("rate_limited", f3Events[1]["reason"])
                assertEquals("fallback_success", f3Events[2]["flowOutcome"])
                assertEquals("novel", f3Events[2]["contentType"])

                // 4) Failure & cancellation recording + 503 persistence across restart
                telemetryHttpStatus.set(503)
                val f4 = client.beginTelemetryFlow(42L, SearchCacheKind.ILLUST, "cancel-me")!!
                var caughtCancel = false
                try {
                    f4.observeFirst {
                        f4.track(SearchCachePage.FIRST, route = BorrowTelemetryRoute.PREVIEW_DIRECT) {
                            throw CancellationException("user left")
                        }
                    }
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
                assertTrue(caughtCancel)

                val f5 = client.beginTelemetryFlow(99L, SearchCacheKind.ILLUST, "http-fail")!!
                var caughtFail = false
                try {
                    f5.observeFirst {
                        f5.track(SearchCachePage.FIRST, route = BorrowTelemetryRoute.PREVIEW_DIRECT) {
                            throw FakeHttpException(502)
                        }
                    }
                } catch (_: FakeHttpException) {
                    caughtFail = true
                }
                assertTrue(caughtFail)

                // Flush fails with 503 -> persisted durably to disk
                assertEquals(0, client.flushTelemetry())
            } finally {
                client.close()
            }

            // Restart a fresh client pointing at same storageDirectory: recovers persisted events grouped by UID!
            // Note: f5 (uid=99) was the last active UID and wrote its session to disk before the 503.
            telemetryHttpStatus.set(200)
            receivedBatches.clear()
            receivedHeaders.clear()
            val restarted = buildClient()
            try {
                // Logout flushes the active session's uid=99 BEFORE revoking the session!
                restarted.logout()
                assertEquals(1, logoutSeenAtBatchCount.get())
                assertEquals("Bearer ps_borrow_at_brw_uid99.sig", receivedHeaders[0]["auth"])
                val uid99Events = MinimalJson.asList(receivedBatches[0]["events"])!!
                    .map { MinimalJson.asObject(it)!! }
                assertEquals(3, uid99Events.size)
                assertEquals("http", uid99Events[1]["errorType"])
                assertEquals(502, MinimalJson.asInt(uid99Events[1]["httpStatus"]))
                assertEquals("total_failure", uid99Events[2]["flowOutcome"])

                // Remaining uid=42 events flush under uid=42's own token
                val remaining = restarted.flushTelemetry()
                assertEquals(3, remaining)
                assertEquals(2, receivedBatches.size)
                assertEquals("Bearer ps_borrow_at_brw_uid42.sig", receivedHeaders[1]["auth"])
                val uid42Events = MinimalJson.asList(receivedBatches[1]["events"])!!
                    .map { MinimalJson.asObject(it)!! }
                assertEquals(3, uid42Events.size)
                assertEquals("cancelled", uid42Events[1]["outcome"])
                assertEquals("disposed", uid42Events[1]["reason"])
                assertEquals("cancelled", uid42Events[2]["flowOutcome"])
            } finally {
                restarted.close()
            }
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun permanent400DropsPoisonBatchAnd429RespectsRetryAfterAndAutoFlushThresholdWorks() = runBlocking {
        val statusToReturn = AtomicInteger(400)
        val batchCalls = AtomicInteger(0)
        val deliveredCount = AtomicInteger(0)
        // Exercise negative System.nanoTime() origin so backoff never misfires when monotonicNanos() < 0
        val clock = AdjustableClock(mono = -500_000L)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1/borrow/session") { exchange ->
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val uid = MinimalJson.asLong(MinimalJson.parseObject(raw)["uid"])!!
                val now = clock.wallTimeMillis()
                respond(
                    exchange,
                    201,
                    """{
                        "token_type":"Bearer",
                        "access_token":"ps_borrow_at_brw_uid$uid.sig",
                        "expires_in":600,
                        "access_expires_at":${now + 600_000L},
                        "refresh_token":"ps_borrow_rt_brw_uid$uid.sig",
                        "refresh_expires_in":2592000,
                        "refresh_expires_at":${now + 2_592_000_000L},
                        "uid":$uid,
                        "scope":"nana7mi:borrow",
                        "app":"pexiov"
                    }""".trimIndent(),
                )
            }
            server.createContext("/v1/account/nana7mi/telemetry/batch") { exchange ->
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                batchCalls.incrementAndGet()
                when (val st = statusToReturn.get()) {
                    429 -> {
                        exchange.responseHeaders.add("Retry-After", "5")
                        respond(exchange, 429, """{"error":"rate_limited"}""")
                    }
                    200 -> {
                        val events = MinimalJson.asList(MinimalJson.parseObject(raw)["events"]) ?: emptyList()
                        deliveredCount.addAndGet(events.size)
                        respond(exchange, 200, """{"ok":true,"accepted":${events.size},"stored":${events.size},"duplicate":0,"rejected":0}""")
                    }
                    else -> respond(exchange, st, """{"error":"invalid_request"}""")
                }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}/"
            val store = PixShaftSessionStore.inMemory()
            val client = PixShaftBorrowClient.create {
                clientId = "ps_tel_client"
                clientSecret = "tel-secret-0123456789"
                borrowSource = BorrowSource.variant("pexiov", "debug")
                this.baseUrl = baseUrl
                sessionStore = store
                this.clock = clock
                telemetryPolicy = BorrowTelemetryPolicy.create {
                    flushIntervalMs = 60_000L
                    flushThresholdEvents = 3
                    retryDelayMs = 1_000L
                }
            }
            try {
                // 1) 400 permanently drops the rejected batch so queue does not stay wedged
                val f1 = client.beginTelemetryFlow(77L, SearchCacheKind.ILLUST, "drop-me", BorrowTelemetryRoute.PREVIEW_DIRECT)!!
                f1.observeFirst { f1.track(SearchCachePage.FIRST) { "ok" } }
                assertEquals(0, client.flushTelemetry())
                assertTrue(store.loadPendingTelemetryEvents().isEmpty())

                // 2) 429 keeps events queued in store, then subsequent flush after recovery delivers them
                statusToReturn.set(429)
                val f2 = client.beginTelemetryFlow(77L, SearchCacheKind.ILLUST, "retry-me", BorrowTelemetryRoute.PREVIEW_DIRECT)!!
                f2.observeFirst { f2.track(SearchCachePage.FIRST) { "ok" } }
                assertEquals(0, client.flushTelemetry())
                assertEquals(3, store.loadPendingTelemetryEvents().size)

                statusToReturn.set(200)
                assertEquals(3, client.flushTelemetry())
                assertEquals(3, deliveredCount.get())
                assertTrue(store.loadPendingTelemetryEvents().isEmpty())

                // 3) Reaching flushThresholdEvents (=3) triggers automatic background flush without manual call
                val f3 = client.beginTelemetryFlow(77L, SearchCacheKind.ILLUST, "auto-flush", BorrowTelemetryRoute.PREVIEW_DIRECT)!!
                f3.observeFirst { f3.track(SearchCachePage.FIRST) { "ok" } }
                val deadline = System.nanoTime() + 3_000_000_000L
                while (deliveredCount.get() < 6 && System.nanoTime() < deadline) {
                    Thread.sleep(20)
                }
                assertEquals(6, deliveredCount.get())
            } finally {
                client.close()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun respond(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
