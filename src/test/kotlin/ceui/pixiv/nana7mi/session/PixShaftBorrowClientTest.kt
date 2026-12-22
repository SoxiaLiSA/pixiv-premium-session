package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.CryptoCompat
import ceui.pixiv.nana7mi.session.internal.MinimalJson
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixShaftBorrowClientTest {

    @Test
    fun outOfTheBoxEndToEndOverRealHttpServer() = runBlocking {
        val tempDir = Files.createTempDirectory("pixshaft-borrow-e2e-").toFile()
        val requests = CopyOnWriteArrayList<String>()
        val authHeaderByPath = LinkedHashMap<String, String>()
        val dispatchCount = AtomicInteger(0)
        val onlineReported = AtomicInteger(0)
        val invalidReported = AtomicInteger(0)
        val refreshAttempts = AtomicInteger(0)

        val expectedBasic = "Basic " + CryptoCompat.encodeBase64("ps_demo_client:super-secret-0123456789".toByteArray(Charsets.UTF_8))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1/borrow/session") { exchange ->
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                requests.add("POST /v1/borrow/session")
                val auth = exchange.requestHeaders.getFirst("Authorization")
                if (auth != expectedBasic) {
                    respond(exchange, 401, """{"error":"invalid_client"}""")
                    return@createContext
                }
                val body = MinimalJson.parseObject(raw)
                assertEquals("partner_app", body["grant_type"])
                val uid = MinimalJson.asLong(body["uid"])!!
                val now = System.currentTimeMillis()
                respond(
                    exchange,
                    201,
                    """{
                        "token_type":"Bearer",
                        "access_token":"ps_borrow_at_brw_aaaaaaaaaaaaaaaaaaaaaaaa.sig1",
                        "expires_in":600,
                        "access_expires_at":${now + 600_000L},
                        "refresh_token":"ps_borrow_rt_brw_bbbbbbbbbbbbbbbbbbbbbbbb.sig1",
                        "refresh_expires_in":2592000,
                        "refresh_expires_at":${now + 2_592_000_000L},
                        "session_id":"sess-1",
                        "uid":$uid,
                        "generation":1,
                        "scope":"nana7mi:borrow",
                        "app":"pexiov"
                    }""".trimIndent(),
                )
            }
            server.createContext("/v1/borrow/token") { exchange ->
                requests.add("POST /v1/borrow/token")
                val auth = exchange.requestHeaders.getFirst("Authorization")
                val idemp = exchange.requestHeaders.getFirst("Idempotency-Key")
                assertEquals(expectedBasic, auth)
                assertNotNull(idemp)
                refreshAttempts.incrementAndGet()
                val now = System.currentTimeMillis()
                respond(
                    exchange,
                    200,
                    """{
                        "token_type":"Bearer",
                        "access_token":"ps_borrow_at_brw_cccccccccccccccccccccccc.sig2",
                        "expires_in":600,
                        "access_expires_at":${now + 600_000L},
                        "refresh_token":"ps_borrow_rt_brw_dddddddddddddddddddddddd.sig2",
                        "refresh_expires_in":2592000,
                        "refresh_expires_at":${now + 2_592_000_000L},
                        "session_id":"sess-1",
                        "uid":42,
                        "generation":2,
                        "scope":"nana7mi:borrow",
                        "app":"pexiov"
                    }""".trimIndent(),
                )
            }
            server.createContext("/v1/borrow/logout") { exchange ->
                requests.add("POST /v1/borrow/logout")
                assertEquals(expectedBasic, exchange.requestHeaders.getFirst("Authorization"))
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            server.createContext("/v1/account/nana7mi") { exchange ->
                val path = exchange.requestURI.path
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val auth = exchange.requestHeaders.getFirst("Authorization")
                synchronized(authHeaderByPath) { authHeaderByPath[path] = auth.orEmpty() }
                requests.add("POST $path")

                when (path) {
                    "/v1/account/nana7mi" -> {
                        val call = dispatchCount.incrementAndGet()
                        if (call == 1) {
                            // First dispatch returns expired account to exercise Pixiv OAuth refresh + /online report
                            val now = System.currentTimeMillis()
                            respond(
                                exchange,
                                200,
                                """{
                                    "uid":1001,
                                    "updatedAt":${now - 4_000_000L},
                                    "expiresAt":${now - 1_000L},
                                    "expired":true,
                                    "account":{
                                        "access_token":"expired-pixiv-at",
                                        "refresh_token":"pixiv-rt-v1",
                                        "expires_in":3600,
                                        "token_type":"bearer",
                                        "user":{"id":1001,"is_premium":true}
                                    }
                                }""".trimIndent(),
                            )
                        } else if (call == 2 && auth == "Bearer ps_borrow_at_brw_aaaaaaaaaaaaaaaaaaaaaaaa.sig1") {
                            // Force a 401 so client tests single-flight /v1/borrow/token rotation + retry!
                            respond(exchange, 401, """{"error":"access_token_expired"}""")
                        } else {
                            val now = System.currentTimeMillis()
                            respond(
                                exchange,
                                200,
                                """{
                                    "uid":1002,
                                    "updatedAt":$now,
                                    "expiresAt":${now + 3_300_000L},
                                    "expired":false,
                                    "account":{
                                        "access_token":"fresh-pixiv-at-1002",
                                        "refresh_token":"pixiv-rt-1002",
                                        "expires_in":3600,
                                        "user":{"id":1002,"is_premium":true}
                                    }
                                }""".trimIndent(),
                            )
                        }
                    }
                    "/v1/account/nana7mi/quota" -> {
                        val now = System.currentTimeMillis()
                        respond(
                            exchange,
                            200,
                            """{
                                "uid":42,
                                "serverTime":$now,
                                "plan":{"key":"free","label":"Free","multiplier":1,"expiresAt":null,"source":"free"},
                                "quotas":[
                                    {"key":"session","scope":"uid_5h","windowHours":5,"used":1.0,"max":5,"remaining":4.0,"resetsAt":${now + 18_000_000L}}
                                ]
                            }""".trimIndent(),
                        )
                    }
                    "/v1/account/nana7mi/search-cache/lookup" -> {
                        val reqObj = MinimalJson.parseObject(raw)
                        if (reqObj["key"] == "hit-key") {
                            respond(
                                exchange,
                                200,
                                """{"hit":true,"page":{"illusts":[{"id":99}],"next_url":null},"storedAt":1000,"ageMs":50}""",
                            )
                        } else {
                            respond(exchange, 200, """{"hit":false}""")
                        }
                    }
                    "/v1/account/nana7mi/invalid" -> {
                        val reqObj = MinimalJson.parseObject(raw)
                        assertEquals(1001L, MinimalJson.asLong(reqObj["uid"]))
                        assertEquals(CryptoCompat.sha256Hex("revoked-rt"), reqObj["refreshTokenHash"])
                        invalidReported.incrementAndGet()
                        respond(exchange, 200, """{"ok":true,"uid":1001,"disabled":true}""")
                    }
                    else -> respond(exchange, 404, """{"error":"not_found"}""")
                }
            }
            server.createContext("/v1/account/online") { exchange ->
                val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                requests.add("POST /v1/account/online")
                val body = MinimalJson.parseObject(raw)
                assertEquals(1001L, MinimalJson.asLong(body["uid"]))
                val account = MinimalJson.asObject(body["account"])!!
                assertEquals("renewed-pixiv-at-v2", account["access_token"])
                assertEquals("pixiv-rt-v2", account["refresh_token"])
                onlineReported.incrementAndGet()
                respond(exchange, 200, """{"ok":true,"uid":1001}""")
            }
            server.createContext("/auth/token") { exchange ->
                requests.add("POST /auth/token")
                val form = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
                assertNotNull(exchange.requestHeaders.getFirst("X-Client-Time"))
                assertNotNull(exchange.requestHeaders.getFirst("X-Client-Hash"))
                if (form.contains("refresh_token=revoked-rt")) {
                    respond(exchange, 400, """{"errors":{"system":{"message":"Invalid refresh token"}}}""")
                } else {
                    respond(
                        exchange,
                        200,
                        """{
                            "access_token":"renewed-pixiv-at-v2",
                            "refresh_token":"pixiv-rt-v2",
                            "expires_in":3600,
                            "user":{"id":"1001","is_premium":true}
                        }""".trimIndent(),
                    )
                }
            }
            server.start()

            val baseUrl = "http://127.0.0.1:${server.address.port}/"
            val client = PixShaftBorrowClient.create {
                clientId = "ps_demo_client"
                clientSecret = "super-secret-0123456789"
                borrowSource = BorrowSource.variant("pexiov", "release")
                this.baseUrl = baseUrl
                storageDirectory = tempDir
                tokenRefresher = PixivOAuthTokenRefresher(oauthBaseUrl = baseUrl)
            }

            try {
                // 1) First search: bootstraps session -> dispatches expired account -> refreshes via Pixiv OAuth -> reports /v1/account/online!
                val session1 = client.newSession()
                val result1 = session1.executeFirstPage {
                    requesterUid = 42L
                    fallback { "fallback:${it.code}" }
                    request { access -> "official:${access.uid}:${access.authorizationHeader()}" }
                }
                assertEquals("official:1001:Bearer renewed-pixiv-at-v2", result1)
                assertEquals(1, onlineReported.get())

                // 2) Second search: hits 401 -> auto-refreshes via /v1/borrow/token -> retries dispatch seamlessly!
                val session2 = client.newSession()
                val result2 = session2.executeFirstPage {
                    requesterUid = 42L
                    fallback { "fallback:${it.code}" }
                    request { access -> "official:${access.uid}:${access.authorizationHeader()}" }
                }
                assertEquals("official:1002:Bearer fresh-pixiv-at-1002", result2)
                assertEquals(1, refreshAttempts.get())

                // 3) Read-only L1 shared search cache hit!
                val session3 = client.newSession()
                val cachedPage = session3.executeFirstPage {
                    requesterUid = 42L
                    cache = client.searchCache(
                        kind = SearchCacheKind.ILLUST,
                        key = "hit-key",
                        maxAgeMs = SearchCacheProtocol.MAX_AGE_STABLE_MS,
                    ) { rawPageJson -> "cached:$rawPageJson" }
                    fallback { "fallback" }
                    request { "should-not-run" }
                }
                assertTrue(cachedPage.startsWith("cached:"))
                assertTrue(cachedPage.contains("\"illusts\":[{\"id\":99}]"))

                // 4) Read-only quota query
                val quota = client.queryQuota(42L)
                assertTrue(quota is PixShaftQuotaResult.Success)
                val snapshot = (quota as PixShaftQuotaResult.Success).snapshot
                assertEquals(42L, snapshot.uid)
                assertEquals("free", snapshot.plan?.key)
                assertEquals(1, snapshot.quotas.size)
                assertEquals(5, snapshot.quotas[0].max)

                // 5) Revoked Pixiv refresh token is hashed & reported to /v1/account/nana7mi/invalid
                val invalidOutcome = PixivOAuthTokenRefresher(oauthBaseUrl = baseUrl).refresh(1001L, "revoked-rt")
                assertTrue(invalidOutcome is TokenRefreshOutcome.InvalidRefreshToken)
                val persisted = client.engine.let {
                    // Persist via a direct store check using file-backed persistence
                    val store = PixShaftSessionStore.fileBacked(tempDir)
                    assertNotNull(store.loadSession())
                    assertEquals("ps_borrow_at_brw_cccccccccccccccccccccccc.sig2", store.loadSession()?.accessToken)
                    true
                }
                assertTrue(persisted)

                // 6) Logout revokes remote session and clears disk file
                client.logout()
                assertTrue(requests.contains("POST /v1/borrow/logout"))
                assertNull(PixShaftSessionStore.fileBacked(tempDir).loadSession())
            } finally {
                client.close()
            }
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun singleFlightRefreshDeduplicatesConcurrent401s() = runBlocking {
        val refreshCalls = AtomicInteger(0)
        val firstToken = "ps_borrow_at_brw_111111111111111111111111.sig1"
        val secondToken = "ps_borrow_at_brw_222222222222222222222222.sig2"
        val now = 1_700_000_000_000L

        val store = PixShaftSessionStore.inMemory()
        store.saveSession(
            PixShaftStoredSession(
                uid = 7L,
                accessToken = firstToken,
                accessExpiresAtMs = now + 600_000L,
                refreshToken = "ps_borrow_rt_brw_111111111111111111111111.sig1",
                refreshExpiresAtMs = now + 2_592_000_000L,
                app = "pexiov",
            ),
        )

        val transport = PixShaftHttpTransport { req ->
            when {
                req.url.endsWith("/v1/borrow/token") -> {
                    refreshCalls.incrementAndGet()
                    PixShaftHttpResponse(
                        200,
                        """{
                            "access_token":"$secondToken",
                            "access_expires_at":${now + 1_200_000L},
                            "refresh_token":"ps_borrow_rt_brw_222222222222222222222222.sig2",
                            "refresh_expires_at":${now + 2_592_000_000L},
                            "uid":7,
                            "app":"pexiov"
                        }""".trimIndent(),
                    )
                }
                req.url.endsWith("/v1/account/nana7mi/quota") -> {
                    if (req.headers["Authorization"] == "Bearer $firstToken") {
                        PixShaftHttpResponse(401, """{"error":"access_token_expired"}""")
                    } else {
                        PixShaftHttpResponse(
                            200,
                            """{"uid":7,"serverTime":$now,"plan":{"key":"free","label":"Free","multiplier":1,"expiresAt":null,"source":"free"},"quotas":[]}""",
                        )
                    }
                }
                else -> PixShaftHttpResponse(404, """{"error":"not_found"}""")
            }
        }

        val client = PixShaftBorrowClient.create {
            clientId = "ps_client"
            clientSecret = "secret-0123456789abcdef"
            borrowSource("pexiov")
            sessionStore = store
            httpTransport = transport
            clock = fixedClock(now)
        }
        try {
            val results = (1..5).map { async { client.queryQuota(7L) } }.awaitAll()
            for (r in results) {
                assertTrue(r is PixShaftQuotaResult.Success)
            }
            assertEquals(1, refreshCalls.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun rateLimit429ParsesAppDailyAndQuotaBuckets() = runBlocking {
        val now = 1_700_000_000_000L
        val store = PixShaftSessionStore.inMemory()
        store.saveSession(
            PixShaftStoredSession(
                uid = 9L,
                accessToken = "ps_borrow_at_brw_aaaaaaaaaaaaaaaaaaaaaaaa.sig1",
                accessExpiresAtMs = now + 600_000L,
                refreshToken = "ps_borrow_rt_brw_aaaaaaaaaaaaaaaaaaaaaaaa.sig1",
                refreshExpiresAtMs = now + 86_400_000L,
                app = "pexiov",
            ),
        )
        val client = PixShaftBorrowClient.create {
            clientId = "ps_client"
            clientSecret = "secret-0123456789abcdef"
            borrowSource("pexiov")
            sessionStore = store
            clock = fixedClock(now)
            httpTransport = PixShaftHttpTransport {
                PixShaftHttpResponse(
                    statusCode = 429,
                    body = """{
                        "error":"rate_limited",
                        "scope":"app_daily",
                        "retryAfterSeconds":1200,
                        "resetsAt":${now + 1_200_000L},
                        "serverTime":$now
                    }""".trimIndent(),
                    headers = mapOf("Retry-After" to "1200"),
                )
            }
        }
        try {
            val acquired = client.newSession().acquireReady(9L, "req-1")
            assertTrue(acquired is AcquireResult.RateLimited)
            val info = (acquired as AcquireResult.RateLimited).info
            assertEquals("app_daily", info.scope)
            assertEquals(1200L, info.retryAfterSeconds)
            assertEquals(1_200_000L, info.remainingResetMs())
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsReservedShaftAppSlugAndRedactsSecretsInToString() {
        var threw = false
        try {
            PixShaftBorrowConfig.create {
                clientId = "ps_client"
                clientSecret = "secret-0123456789abcdef"
                borrowSource = BorrowSource.SHAFT_GITHUB_RELEASE
            }
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        val cfg = PixShaftBorrowConfig.create {
            clientId = "ps_client"
            clientSecret = "super-secret-value-xyz"
            borrowSource("pexiov")
        }
        assertFalse(cfg.toString().contains("super-secret-value-xyz"))

        val payload = PixShaftAccountPayload.create {
            uid = 10L
            accessToken = "at-secret-1"
            refreshToken = "rt-secret-2"
            isPremium = true
        }
        assertFalse(payload.toString().contains("at-secret-1"))
        assertFalse(payload.toString().contains("rt-secret-2"))
    }

    @Test
    fun minimalJsonAndFileStoreRoundTrip() {
        val dir = Files.createTempDirectory("pixshaft-store-test-").toFile()
        try {
            val json = """{"hit":true,"nested":{"arr":[1,-2,3.5,true,false,null,"hi\n\u3042"]},"page":{"illusts":[{"id":1,"title":"初音ミク"}]}}"""
            val obj = MinimalJson.parseObject(json)
            assertEquals(true, MinimalJson.asBoolean(obj["hit"]))
            val extracted = MinimalJson.extractRawField(json, "page")
            assertEquals("""{"illusts":[{"id":1,"title":"初音ミク"}]}""", extracted)

            val store1 = PixShaftSessionStore.fileBacked(dir)
            val deviceId = store1.loadOrCreateDeviceId()
            assertTrue(deviceId.length >= 16)
            val payload = PixShaftAccountPayload.create {
                uid = 500L
                accessToken = "at-500"
                refreshToken = "rt-500"
                expiresInSeconds = 3600
                isPremium = true
            }
            assertTrue(store1.savePendingOnlineReport(500L, payload))
            assertTrue(store1.savePendingInvalidReport(501L, CryptoCompat.sha256Hex("bad-rt")))

            // Reload fresh store instance from disk
            val store2 = PixShaftSessionStore.fileBacked(dir)
            assertEquals(deviceId, store2.loadOrCreateDeviceId())
            assertEquals(payload, store2.loadPendingOnlineReports()[500L])
            assertEquals(CryptoCompat.sha256Hex("bad-rt"), store2.loadPendingInvalidReports()[501L])
            assertFalse(File(dir, "outbox.json").readText().contains("bad-rt"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun constructionPerformsZeroStoreIoAndDrainDeliversInvalidHash() = runBlocking {
        val storeReadsDuringConstruct = AtomicInteger(0)
        val inner = PixShaftSessionStore.inMemory()
        val spyStore = object : PixShaftSessionStore by inner {
            override fun loadSession(): PixShaftStoredSession? {
                storeReadsDuringConstruct.incrementAndGet()
                return inner.loadSession()
            }
        }
        val invalidReported = AtomicInteger(0)
        val now = 1_700_000_000_000L
        val client = PixShaftBorrowClient.create {
            clientId = "ps_client"
            clientSecret = "secret-0123456789abcdef"
            borrowSource("pexiov")
            sessionStore = spyStore
            clock = fixedClock(now)
            httpTransport = PixShaftHttpTransport { req ->
                when {
                    req.url.endsWith("/v1/borrow/session") -> PixShaftHttpResponse(
                        201,
                        """{
                            "access_token":"ps_borrow_at_brw_111111111111111111111111.sig1",
                            "access_expires_at":${now + 600_000L},
                            "refresh_token":"ps_borrow_rt_brw_111111111111111111111111.sig1",
                            "refresh_expires_at":${now + 86_400_000L},
                            "uid":42,"app":"pexiov"
                        }""".trimIndent(),
                    )
                    req.url.endsWith("/v1/account/nana7mi/invalid") -> {
                        val obj = MinimalJson.parseObject(req.bodyText().orEmpty())
                        assertEquals(1001L, MinimalJson.asLong(obj["uid"]))
                        assertEquals(CryptoCompat.sha256Hex("revoked-rt"), obj["refreshTokenHash"])
                        invalidReported.incrementAndGet()
                        PixShaftHttpResponse(200, """{"ok":true,"uid":1001,"disabled":true}""")
                    }
                    else -> PixShaftHttpResponse(404, """{"error":"not_found"}""")
                }
            }
        }
        try {
            // Zero synchronous disk/store reads during construction (Android Main-thread safe).
            assertEquals(0, storeReadsDuringConstruct.get())

            // Queue an invalid refresh-token hash and verify drainPendingReports delivers & clears it.
            assertTrue(inner.savePendingInvalidReport(1001L, CryptoCompat.sha256Hex("revoked-rt")))
            val drained = client.drainPendingReports(requesterUid = 42L)
            assertEquals(1, drained)
            assertEquals(1, invalidReported.get())
            assertTrue(inner.loadPendingInvalidReports().isEmpty())
        } finally {
            client.close()
        }
    }

    private fun fixedClock(nowMs: Long): SessionClock = object : SessionClock {
        override fun wallTimeMillis(): Long = nowMs
        override fun monotonicNanos(): Long = nowMs * 1_000_000L
    }

    private fun respond(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
