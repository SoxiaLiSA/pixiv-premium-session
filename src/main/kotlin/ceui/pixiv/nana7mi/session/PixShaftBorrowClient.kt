package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.CryptoCompat
import ceui.pixiv.nana7mi.session.internal.MinimalJson
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Immutable configuration for [PixShaftBorrowClient].
 *
 * Obtain [clientId] and [clientSecret] from the PixShaft Developer Platform
 * (`https://pixshaft.com/developer`) after your application is approved for Premium session borrow.
 *
 * Non-`data` immutable class with [Builder] / [newBuilder] and secret redaction in [toString].
 */
public class PixShaftBorrowConfig private constructor(
    public val clientId: String,
    public val clientSecret: String,
    public val borrowSource: BorrowSource,
    public val baseUrl: String,
    public val storageDirectory: File?,
    public val sessionStore: PixShaftSessionStore?,
    public val httpTransport: PixShaftHttpTransport,
    public val pixivHttpTransport: PixShaftHttpTransport?,
    public val tokenRefresher: AccountTokenRefresher?,
    public val authFailureClassifier: AuthFailureClassifier,
    public val accessPolicy: SessionAccessPolicy,
    public val retryPolicy: NetworkRetryPolicy,
    public val transportFailureClassifier: TransportFailureClassifier,
    public val requestIdGenerator: RequestIdGenerator,
    public val clock: SessionClock,
    public val observer: SessionObserver,
    public val tokenValidDurationMs: Long,
    public val ioDispatcher: CoroutineDispatcher,
    public val appVersion: String,
    public val appChannel: String,
    public val telemetryEnabled: Boolean,
    public val telemetryErrorClassifier: BorrowTelemetryErrorClassifier,
    public val telemetryPolicy: BorrowTelemetryPolicy,
) {
    /** Creates a mutable [Builder] initialized with all properties of this config. */
    public fun newBuilder(): Builder = Builder()
        .clientId(clientId)
        .clientSecret(clientSecret)
        .borrowSource(borrowSource)
        .baseUrl(baseUrl)
        .storageDirectory(storageDirectory)
        .sessionStore(sessionStore)
        .httpTransport(httpTransport)
        .pixivHttpTransport(pixivHttpTransport)
        .tokenRefresher(tokenRefresher)
        .authFailureClassifier(authFailureClassifier)
        .accessPolicy(accessPolicy)
        .retryPolicy(retryPolicy)
        .transportFailureClassifier(transportFailureClassifier)
        .requestIdGenerator(requestIdGenerator)
        .clock(clock)
        .observer(observer)
        .tokenValidDurationMs(tokenValidDurationMs)
        .ioDispatcher(ioDispatcher)
        .appVersion(appVersion)
        .appChannel(appChannel)
        .telemetryEnabled(telemetryEnabled)
        .telemetryErrorClassifier(telemetryErrorClassifier)
        .telemetryPolicy(telemetryPolicy)

    override fun toString(): String =
        "PixShaftBorrowConfig(clientId=$clientId, clientSecret=<redacted>, borrowSource=$borrowSource, baseUrl=$baseUrl)"

    @Nana7miDsl
    public class Builder {
        public var clientId: String = ""
        public var clientSecret: String = ""
        public var borrowSource: BorrowSource? = null
        public var baseUrl: String = DEFAULT_BASE_URL
        public var storageDirectory: File? = null
        public var sessionStore: PixShaftSessionStore? = null
        public var httpTransport: PixShaftHttpTransport? = null
        public var pixivHttpTransport: PixShaftHttpTransport? = null
        public var tokenRefresher: AccountTokenRefresher? = null
        public var authFailureClassifier: AuthFailureClassifier = AuthFailureClassifier.NEVER
        public var accessPolicy: SessionAccessPolicy = SessionAccessPolicy.ALWAYS_ALLOWED
        public var retryPolicy: NetworkRetryPolicy = NetworkRetryPolicy.DEFAULT
        public var transportFailureClassifier: TransportFailureClassifier = TransportFailureClassifier.DEFAULT
        public var requestIdGenerator: RequestIdGenerator = RequestIdGenerator.UUID
        public var clock: SessionClock = SessionClock.SYSTEM
        public var observer: SessionObserver = SessionObserver.NO_OP
        public var tokenValidDurationMs: Long = Nana7miSessionConfig.DEFAULT_TOKEN_VALID_DURATION_MS
        public var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        public var appVersion: String = "unknown"
        public var appChannel: String = ""
        public var telemetryEnabled: Boolean = true
        public var telemetryErrorClassifier: BorrowTelemetryErrorClassifier = BorrowTelemetryErrorClassifier.DEFAULT
        public var telemetryPolicy: BorrowTelemetryPolicy = BorrowTelemetryPolicy.DEFAULT

        public fun clientId(clientId: String): Builder = apply { this.clientId = clientId }
        public fun clientSecret(clientSecret: String): Builder = apply { this.clientSecret = clientSecret }
        public fun borrowSource(source: BorrowSource): Builder = apply { this.borrowSource = source }
        public fun borrowSource(id: String): Builder = apply { this.borrowSource = BorrowSource.of(id) }
        public fun borrowSource(app: String, vararg qualifiers: String): Builder = apply {
            this.borrowSource = BorrowSource.variant(app, *qualifiers)
        }
        public fun baseUrl(baseUrl: String): Builder = apply { this.baseUrl = baseUrl }
        public fun storageDirectory(directory: File?): Builder = apply { this.storageDirectory = directory }
        public fun sessionStore(store: PixShaftSessionStore?): Builder = apply { this.sessionStore = store }
        public fun httpTransport(transport: PixShaftHttpTransport?): Builder = apply { this.httpTransport = transport }
        public fun pixivHttpTransport(transport: PixShaftHttpTransport?): Builder = apply {
            this.pixivHttpTransport = transport
        }
        public fun tokenRefresher(refresher: AccountTokenRefresher?): Builder = apply {
            this.tokenRefresher = refresher
        }
        public fun authFailureClassifier(classifier: AuthFailureClassifier): Builder = apply {
            this.authFailureClassifier = classifier
        }
        public fun accessPolicy(policy: SessionAccessPolicy): Builder = apply { this.accessPolicy = policy }
        public fun retryPolicy(policy: NetworkRetryPolicy): Builder = apply { this.retryPolicy = policy }
        public fun transportFailureClassifier(classifier: TransportFailureClassifier): Builder = apply {
            this.transportFailureClassifier = classifier
        }
        public fun requestIdGenerator(generator: RequestIdGenerator): Builder = apply {
            this.requestIdGenerator = generator
        }
        public fun clock(clock: SessionClock): Builder = apply { this.clock = clock }
        public fun observer(observer: SessionObserver): Builder = apply { this.observer = observer }
        public fun tokenValidDurationMs(ms: Long): Builder = apply { this.tokenValidDurationMs = ms }
        public fun ioDispatcher(dispatcher: CoroutineDispatcher): Builder = apply { this.ioDispatcher = dispatcher }
        public fun appVersion(version: String): Builder = apply { this.appVersion = version }
        public fun appChannel(channel: String): Builder = apply { this.appChannel = channel }
        public fun telemetryEnabled(enabled: Boolean): Builder = apply { this.telemetryEnabled = enabled }
        public fun telemetryErrorClassifier(classifier: BorrowTelemetryErrorClassifier): Builder = apply {
            this.telemetryErrorClassifier = classifier
        }
        public fun telemetryPolicy(policy: BorrowTelemetryPolicy): Builder = apply {
            this.telemetryPolicy = policy
        }

        public fun build(): PixShaftBorrowConfig {
            val cleanClientId = clientId.trim()
            require(cleanClientId.isNotEmpty()) { "clientId must not be blank" }
            require(clientSecret.isNotBlank()) { "clientSecret must not be blank" }
            val resolvedSource = requireNotNull(borrowSource) { "borrowSource must be configured" }
            require(!resolvedSource.isApp(BorrowSource.APP_SHAFT)) {
                "borrowSource must identify your third-party app (not reserved '${BorrowSource.APP_SHAFT}')"
            }
            val cleanBaseUrl = baseUrl.trim()
            require(cleanBaseUrl.startsWith("https://") || cleanBaseUrl.startsWith("http://")) {
                "baseUrl must use HTTP(S): $cleanBaseUrl"
            }
            require(tokenValidDurationMs > 0L) { "tokenValidDurationMs must be positive" }
            val resolvedTransport = httpTransport ?: PixShaftHttpTransport.default(ioDispatcher = ioDispatcher)
            val resolvedVersion = appVersion.trim().ifEmpty { "unknown" }.take(BorrowTelemetryEvent.VERSION_MAX_CHARS)
            val derivedChannel = resolvedSource.id
                .removePrefix("${resolvedSource.app}-")
                .takeIf { it != resolvedSource.id && it.isNotBlank() }
                ?: "default"
            val resolvedChannel = appChannel.trim().ifEmpty { derivedChannel }.take(BorrowTelemetryEvent.VERSION_MAX_CHARS)
            return PixShaftBorrowConfig(
                clientId = cleanClientId,
                clientSecret = clientSecret,
                borrowSource = resolvedSource,
                baseUrl = cleanBaseUrl.trimEnd('/') + "/",
                storageDirectory = storageDirectory,
                sessionStore = sessionStore,
                httpTransport = resolvedTransport,
                pixivHttpTransport = pixivHttpTransport,
                tokenRefresher = tokenRefresher,
                authFailureClassifier = authFailureClassifier,
                accessPolicy = accessPolicy,
                retryPolicy = retryPolicy,
                transportFailureClassifier = transportFailureClassifier,
                requestIdGenerator = requestIdGenerator,
                clock = clock,
                observer = observer,
                tokenValidDurationMs = tokenValidDurationMs,
                ioDispatcher = ioDispatcher,
                appVersion = resolvedVersion,
                appChannel = resolvedChannel,
                telemetryEnabled = telemetryEnabled,
                telemetryErrorClassifier = telemetryErrorClassifier,
                telemetryPolicy = telemetryPolicy,
            )
        }
    }

    public companion object {
        public const val DEFAULT_BASE_URL: String = "https://pixshaft.com/"

        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): PixShaftBorrowConfig =
            Builder().apply(block).build()
    }
}

/**
 * Out-of-the-box PixShaft Premium borrow client for third-party Kotlin/JVM and Android apps.
 *
 * Handles the complete PixShaft Developer Platform integration automatically:
 * - Scoped session bootstrap (`POST /v1/borrow/session`), single-flight token rotation with
 *   `Idempotency-Key` (`POST /v1/borrow/token`), transparent 401 refresh-and-replay, and logout
 *   (`POST /v1/borrow/logout`);
 * - Borrowed account dispatch (`POST /v1/account/nana7mi`) and structured 429 quota parsing;
 * - Isolated Pixiv OAuth refresh ([PixivOAuthTokenRefresher]) with durable token-rotation reporting
 *   (`POST /v1/account/online`) and revoked-token quarantine (`POST /v1/account/nana7mi/invalid`);
 * - Optional read-only L1 shared search cache lookups (`POST /v1/account/nana7mi/search-cache/lookup`);
 * - Read-only quota inspection (`POST /v1/account/nana7mi/quota`).
 *
 * Reuse one long-lived instance per process and create a fresh [BorrowedSession] via [newSession]
 * for every new search query.
 */
public class PixShaftBorrowClient(
    config: PixShaftBorrowConfig,
) : Closeable {

    private val baseUrl: String = config.baseUrl
    private val httpTransport: PixShaftHttpTransport = config.httpTransport
    private val clock: SessionClock = config.clock
    private val ioDispatcher: CoroutineDispatcher = config.ioDispatcher
    private val basicAuthHeader: String =
        "Basic " + CryptoCompat.encodeBase64("${config.clientId}:${config.clientSecret}".toByteArray(Charsets.UTF_8))
    private val store: PixShaftSessionStore = config.sessionStore
        ?: config.storageDirectory?.let { PixShaftSessionStore.fileBacked(it) }
        ?: PixShaftSessionStore.inMemory()

    private val authMutex: Mutex = Mutex()
    private val drainMutex: Mutex = Mutex()
    private val telemetryMutex: Mutex = Mutex()
    private val telemetryFlushMutex: Mutex = Mutex()
    private val telemetryBufferLock: Any = Any()
    private val telemetryBuffer: ArrayList<BorrowTelemetryEvent> = ArrayList()
    private val telemetryQueue: ArrayList<BorrowTelemetryEvent> = ArrayList()
    private var telemetryLoaded: Boolean = false
    private var telemetryFlushJob: Job? = null
    private var telemetryNextRetryAtMonoNanos: Long? = null

    private val appVersion: String = config.appVersion
    private val appChannel: String = config.appChannel
    private val telemetryEnabled: Boolean = config.telemetryEnabled
    private val telemetryErrorClassifier: BorrowTelemetryErrorClassifier = config.telemetryErrorClassifier
    private val telemetryPolicy: BorrowTelemetryPolicy = config.telemetryPolicy

    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lastRequesterUid: AtomicLong = AtomicLong(0L)
    private var pendingRefreshOldToken: String? = null
    private var pendingRefreshAttemptId: String? = null

    /** Borrow origin configured for this client. */
    public val borrowSource: BorrowSource = config.borrowSource

    private val reportStoreImpl = PartnerAccountReportStore()

    /** Ready-to-use [Nana7miSessionEngine] backed by PixShaft's scoped partner borrow endpoints. */
    public val engine: Nana7miSessionEngine<PixShaftAccountPayload> = Nana7miSessionEngine(
        Nana7miSessionConfig.create {
            borrowSource = config.borrowSource
            dispatcher = AccountDispatcher { request -> dispatchAccount(request) }
            tokenRefresher = config.tokenRefresher ?: PixivOAuthTokenRefresher(
                httpTransport = config.pixivHttpTransport ?: config.httpTransport,
                clock = config.clock,
            )
            payloadUpdater = PixShaftAccountPayload.PAYLOAD_UPDATER
            reportStore = reportStoreImpl
            authFailureClassifier = config.authFailureClassifier
            accessPolicy = config.accessPolicy
            retryPolicy = config.retryPolicy
            transportFailureClassifier = config.transportFailureClassifier
            requestIdGenerator = config.requestIdGenerator
            clock = config.clock
            observer = config.observer
            tokenValidDurationMs = config.tokenValidDurationMs
            ioDispatcher = config.ioDispatcher
        },
    )

    /** `true` once [close] has been invoked. */
    public val isClosed: Boolean
        get() = engine.isClosed

    /** Creates an isolated [BorrowedSession] for a new search query. */
    public fun newSession(): BorrowedSession<PixShaftAccountPayload> = engine.newSession()

    /**
     * Opens one flow- and request-level borrow telemetry tracker aligned with PixShaft's
     * `/v1/account/nana7mi/telemetry/batch` contract.
     *
     * Returns `null` when telemetry is disabled, the client is closed, or [requesterUid] is not
     * positive. Bind the returned flow to [BorrowedSession.executeFirstPage] and
     * [BorrowedSession.executeNextPage] via [BorrowTelemetryFlow.firstPageHooks] and
     * [BorrowTelemetryFlow.nextPageHooks].
     */
    @JvmOverloads
    public fun beginTelemetryFlow(
        requesterUid: Long,
        contentType: SearchCacheKind,
        query: String,
        initialRoute: BorrowTelemetryRoute = BorrowTelemetryRoute.BORROWED_OFFICIAL,
        initialReason: String? = null,
    ): BorrowTelemetryFlow? {
        if (!telemetryEnabled || isClosed || requesterUid <= 0L) return null
        lastRequesterUid.set(requesterUid)
        return BorrowTelemetryFlow(
            flowId = BorrowTelemetryFlow.newFlowId(),
            requesterUid = requesterUid,
            contentType = contentType,
            query = query.take(BorrowTelemetryEvent.QUERY_MAX_CHARS),
            initialRoute = initialRoute,
            initialReason = initialReason,
            appVersion = appVersion,
            appChannel = appChannel,
            borrowSource = borrowSource,
            clock = clock,
            errorClassifier = telemetryErrorClassifier,
            sink = ::enqueueTelemetryEvent,
        )
    }

    /**
     * Persists and delivers all queued borrow telemetry batches to
     * `POST /v1/account/nana7mi/telemetry/batch`.
     *
     * Returns the total number of events acknowledged by the server in this call.
     */
    public suspend fun flushTelemetry(): Int {
        if (!telemetryEnabled || isClosed) return 0
        return flushTelemetryInternal(onlyUid = null, ignoreBackoff = true)
    }

    /**
     * Queries the read-only borrow quota usage for [requesterUid] (`POST /v1/account/nana7mi/quota`).
     */
    public suspend fun queryQuota(requesterUid: Long): PixShaftQuotaResult {
        if (requesterUid <= 0L) {
            return PixShaftQuotaResult.InvalidResponse(IllegalArgumentException("requesterUid must be positive"))
        }
        return try {
            val body = LinkedHashMap<String, Any?>()
            body["uid"] = requesterUid
            val response = executeAuthenticatedPost(
                requesterUid = requesterUid,
                path = "v1/account/nana7mi/quota",
                bodyMap = body,
            )
            if (!response.isSuccessful) {
                return PixShaftQuotaResult.HttpFailure(response.statusCode)
            }
            val parsed = parseQuotaSnapshot(response.body)
                ?: return PixShaftQuotaResult.InvalidResponse(IOException("Malformed quota response"))
            PixShaftQuotaResult.Success(parsed)
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            PixShaftQuotaResult.NetworkFailure(io)
        } catch (e: Exception) {
            PixShaftQuotaResult.InvalidResponse(e)
        }
    }

    /**
     * Creates a ready-to-use read-only [BorrowedPageCache] for PixShaft's L1 shared search cache
     * (`POST /v1/account/nana7mi/search-cache/lookup`).
     *
     * On a cache hit, [parsePage] receives the raw JSON text of the cached `"page"` object so your
     * app can deserialize it with Gson, Moshi, kotlinx.serialization, or any custom parser. Callers
     * should validate any `next_url` inside the parsed page via [SearchCacheProtocol.isSafePixivNextUrl]
     * before following it with a borrowed access token.
     */
    public fun <T : Any> searchCache(
        kind: SearchCacheKind,
        key: String,
        maxAgeMs: Long,
        parsePage: (pageJson: String) -> T?,
    ): BorrowedPageCache<T> {
        require(key.isNotBlank()) { "cache key must not be blank" }
        require(maxAgeMs > 0L) { "maxAgeMs must be positive" }
        return object : BorrowedPageCache<T> {
            override suspend fun lookup(request: CacheLookupRequest): T? {
                if (request.bypassCache || request.requesterUid <= 0L || request.requestId.isNullOrBlank()) {
                    return null
                }
                val body = LinkedHashMap<String, Any?>()
                body["uid"] = request.requesterUid
                body["kind"] = kind.wire
                body["key"] = key
                body["page"] = request.page.wire
                body["maxAgeMs"] = maxAgeMs
                body["requestId"] = request.requestId
                body["source"] = request.source.id
                body["app"] = request.source.app
                val response = executeAuthenticatedPost(
                    requesterUid = request.requesterUid,
                    path = "v1/account/nana7mi/search-cache/lookup",
                    bodyMap = body,
                    extraHeaders = borrowHeaders(request.source),
                )
                if (!response.isSuccessful) return null
                val root = try {
                    MinimalJson.parseObject(response.body)
                } catch (_: Exception) {
                    return null
                }
                if (MinimalJson.asBoolean(root["hit"]) != true) return null
                val rawPage = MinimalJson.extractRawField(response.body, "page") ?: return null
                return parsePage(rawPage)
            }

            override fun store(request: CacheStoreRequest<T>) {
                // Scoped third-party borrow tokens are read-only shared cache consumers.
            }
        }
    }

    /**
     * Attempts to deliver any queued `/v1/account/online` and `/v1/account/nana7mi/invalid` reports.
     *
     * Returns the number of queued items that were delivered or cleanly cleared.
     */
    @JvmOverloads
    public suspend fun drainPendingReports(requesterUid: Long = 0L): Int = drainMutex.withLock {
        val activeUid = resolveActiveRequesterUid(requesterUid)
        if (activeUid <= 0L) return@withLock 0
        var drained = 0
        val pendingOnline = withContext(ioDispatcher) { store.loadPendingOnlineReports() }
        for ((uid, _) in pendingOnline) {
            val outcome = deliverOnlineReport(activeUid, uid)
            if (outcome == ReportDeliveryOutcome.DELIVERED || outcome == ReportDeliveryOutcome.FAILED) {
                drained++
            }
        }
        val pendingInvalid = withContext(ioDispatcher) { store.loadPendingInvalidReports() }
        for ((uid, hash) in pendingInvalid) {
            if (deliverInvalidReport(activeUid, uid, hash)) {
                drained++
            }
        }
        drained
    }

    /**
     * Flushes pending telemetry for the active session, revokes the current scoped borrow session
     * on PixShaft (`POST /v1/borrow/logout`), and clears local session tokens. Safe to call repeatedly.
     */
    public suspend fun logout() {
        val preLogoutUid = withContext(ioDispatcher) { store.loadSession()?.uid }
            ?: lastRequesterUid.get()
        if (telemetryEnabled && !isClosed && preLogoutUid > 0L && telemetryPolicy.logoutFlushTimeoutMs > 0L) {
            try {
                withTimeoutOrNull(telemetryPolicy.logoutFlushTimeoutMs) {
                    flushTelemetryInternal(onlyUid = preLogoutUid, ignoreBackoff = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort telemetry delivery before revoking the session.
            }
        }
        val (deviceId, stored) = authMutex.withLock {
            withContext(ioDispatcher) {
                val dev = store.loadOrCreateDeviceId()
                val current = store.loadSession()
                store.clearSession()
                pendingRefreshOldToken = null
                pendingRefreshAttemptId = null
                dev to current
            }
        }
        if (stored == null) return
        try {
            val body = LinkedHashMap<String, Any?>()
            body["refresh_token"] = stored.refreshToken
            body["device_id"] = deviceId
            httpTransport.execute(
                PixShaftHttpRequest.create {
                    method = "POST"
                    url = baseUrl + "v1/borrow/logout"
                    header("Authorization", basicAuthHeader)
                    header("Accept", "application/json")
                    body(MinimalJson.encode(body))
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Local session is already cleared; logout is best-effort over network.
        }
    }

    override fun close() {
        backgroundScope.cancel()
        engine.close()
    }

    private fun enqueueTelemetryEvent(event: BorrowTelemetryEvent) {
        if (!telemetryEnabled || isClosed || !event.isValid()) return
        val bufferedSize = synchronized(telemetryBufferLock) {
            while (telemetryBuffer.size >= telemetryPolicy.maxStoredEvents) {
                telemetryBuffer.removeAt(0)
            }
            telemetryBuffer.add(event)
            telemetryBuffer.size
        }
        backgroundScope.launch {
            telemetryMutex.withLock {
                if (isClosed) return@withLock
                drainTelemetryBufferLocked()
                if (telemetryQueue.isNotEmpty()) {
                    val immediate = telemetryQueue.size >= telemetryPolicy.flushThresholdEvents ||
                        bufferedSize >= telemetryPolicy.flushThresholdEvents
                    scheduleTelemetryFlushLocked(immediate = immediate)
                }
            }
        }
    }

    private fun scheduleTelemetryFlush(immediate: Boolean, explicitDelayMs: Long? = null) {
        if (!telemetryEnabled || isClosed) return
        backgroundScope.launch {
            telemetryMutex.withLock {
                if (isClosed) return@withLock
                scheduleTelemetryFlushLocked(immediate = immediate, explicitDelayMs = explicitDelayMs)
            }
        }
    }

    private fun remainingTelemetryBackoffMsLocked(): Long {
        val deadline = telemetryNextRetryAtMonoNanos ?: return 0L
        val remainingNanos = deadline - clock.monotonicNanos()
        if (remainingNanos <= 0L) {
            telemetryNextRetryAtMonoNanos = null
            return 0L
        }
        return (remainingNanos + 999_999L) / 1_000_000L
    }

    private fun scheduleTelemetryFlushLocked(immediate: Boolean, explicitDelayMs: Long? = null) {
        if (!telemetryEnabled || isClosed) return
        val remainingBackoffMs = remainingTelemetryBackoffMsLocked()
        val targetDelayMs = explicitDelayMs?.coerceAtLeast(remainingBackoffMs)
            ?: if (immediate) {
                remainingBackoffMs
            } else {
                maxOf(telemetryPolicy.flushIntervalMs, remainingBackoffMs)
            }
        val existing = telemetryFlushJob
        if (existing != null && existing.isActive) {
            if (!immediate || remainingBackoffMs > 0L) return
            existing.cancel()
        }
        telemetryFlushJob = backgroundScope.launch {
            if (targetDelayMs > 0L) delay(targetDelayMs)
            telemetryMutex.withLock {
                if (telemetryFlushJob === coroutineContext[Job]) {
                    telemetryFlushJob = null
                }
            }
            flushTelemetryInternal(onlyUid = null, ignoreBackoff = false)
        }
    }

    private suspend fun drainTelemetryBufferLocked() {
        if (!telemetryLoaded) {
            val persisted = withContext(ioDispatcher) { store.loadPendingTelemetryEvents() }
            for (rawMap in persisted) {
                val parsed = BorrowTelemetryEvent.fromWireMap(rawMap) ?: continue
                telemetryQueue.add(parsed)
            }
            telemetryLoaded = true
        }
        val drained = synchronized(telemetryBufferLock) {
            if (telemetryBuffer.isEmpty()) {
                emptyList()
            } else {
                ArrayList(telemetryBuffer).also { telemetryBuffer.clear() }
            }
        }
        if (drained.isNotEmpty()) {
            telemetryQueue.addAll(drained)
        }
        var trimmed = false
        while (telemetryQueue.size > telemetryPolicy.maxStoredEvents) {
            telemetryQueue.removeAt(0)
            trimmed = true
        }
        if (drained.isNotEmpty() || trimmed) {
            persistTelemetryQueueLocked()
        }
    }

    private suspend fun persistTelemetryQueueLocked() {
        val wire = telemetryQueue.map { it.toWireMap() }
        withContext(ioDispatcher) { store.savePendingTelemetryEvents(wire) }
    }

    private suspend fun flushTelemetryInternal(onlyUid: Long?, ignoreBackoff: Boolean): Int =
        telemetryFlushMutex.withLock {
            var totalDelivered = 0
            var retryAfterBackoffMs: Long? = null

            while (true) {
                val (targetUid, batch) = telemetryMutex.withLock {
                    drainTelemetryBufferLocked()
                    if (!ignoreBackoff) {
                        val remaining = remainingTelemetryBackoffMsLocked()
                        if (remaining > 0L) {
                            retryAfterBackoffMs = remaining
                            return@withLock 0L to emptyList<BorrowTelemetryEvent>()
                        }
                    }
                    if (telemetryQueue.isEmpty()) {
                        return@withLock 0L to emptyList<BorrowTelemetryEvent>()
                    }
                    val chosenUid = selectBatchUidLocked(onlyUid)
                        ?: return@withLock 0L to emptyList<BorrowTelemetryEvent>()
                    val selected = ArrayList<BorrowTelemetryEvent>(minOf(telemetryPolicy.maxBatchEvents, telemetryQueue.size))
                    for (ev in telemetryQueue) {
                        if (ev.requesterUid == chosenUid) {
                            selected.add(ev)
                            if (selected.size >= telemetryPolicy.maxBatchEvents) break
                        }
                    }
                    chosenUid to selected
                }
                if (batch.isEmpty()) break

                val delivery = postTelemetryBatch(targetUid, batch)
                val sentIds = batch.mapTo(HashSet(batch.size)) { it.eventId }
                when (delivery) {
                    is TelemetryDelivery.Delivered -> {
                        totalDelivered += batch.size
                        telemetryMutex.withLock {
                            drainTelemetryBufferLocked()
                            telemetryQueue.removeAll { it.eventId in sentIds }
                            telemetryNextRetryAtMonoNanos = null
                            persistTelemetryQueueLocked()
                        }
                    }
                    TelemetryDelivery.DropPermanent -> {
                        telemetryMutex.withLock {
                            drainTelemetryBufferLocked()
                            telemetryQueue.removeAll { it.eventId in sentIds }
                            persistTelemetryQueueLocked()
                        }
                    }
                    is TelemetryDelivery.RetryLater -> {
                        val backoffMs = delivery.backoffMs
                        telemetryMutex.withLock {
                            telemetryNextRetryAtMonoNanos = clock.monotonicNanos() + backoffMs * 1_000_000L
                        }
                        retryAfterBackoffMs = backoffMs
                        break
                    }
                }
            }

            if (retryAfterBackoffMs != null) {
                telemetryMutex.withLock {
                    drainTelemetryBufferLocked()
                    if (telemetryQueue.isNotEmpty()) {
                        scheduleTelemetryFlushLocked(immediate = false, explicitDelayMs = retryAfterBackoffMs)
                    }
                }
            }
            totalDelivered
        }

    private suspend fun selectBatchUidLocked(onlyUid: Long?): Long? {
        if (onlyUid != null) {
            return onlyUid.takeIf { uid -> telemetryQueue.any { it.requesterUid == uid } }
        }
        val activeUid = lastRequesterUid.get().takeIf { it > 0L }
            ?: withContext(ioDispatcher) { store.loadSession()?.uid }
        if (activeUid != null && telemetryQueue.any { it.requesterUid == activeUid }) {
            return activeUid
        }
        return telemetryQueue.firstOrNull()?.requesterUid
    }

    private suspend fun postTelemetryBatch(
        requesterUid: Long,
        batch: List<BorrowTelemetryEvent>,
    ): TelemetryDelivery {
        return try {
            val body = LinkedHashMap<String, Any?>(1)
            body["events"] = batch.map { it.toWireMap() }
            val response = executeAuthenticatedPost(
                requesterUid = requesterUid,
                path = "v1/account/nana7mi/telemetry/batch",
                bodyMap = body,
                extraHeaders = borrowHeaders(borrowSource),
            )
            when {
                response.isSuccessful -> {
                    val ackOk = try {
                        val obj = MinimalJson.parseObject(response.body)
                        MinimalJson.asBoolean(obj["ok"]) == true
                    } catch (_: Exception) {
                        false
                    }
                    if (ackOk) TelemetryDelivery.Delivered
                    else TelemetryDelivery.RetryLater(telemetryPolicy.retryDelayMs)
                }
                response.statusCode == 429 -> {
                    val retrySec = response.header("Retry-After")?.trim()?.toLongOrNull()
                    val backoffMs = if (retrySec != null && retrySec > 0L) {
                        (retrySec * 1_000L).coerceIn(1_000L, 3_600_000L)
                    } else {
                        telemetryPolicy.retryDelayMs
                    }
                    TelemetryDelivery.RetryLater(backoffMs)
                }
                response.statusCode == 400 || response.statusCode == 413 || response.statusCode == 422 ->
                    TelemetryDelivery.DropPermanent
                else -> TelemetryDelivery.RetryLater(telemetryPolicy.retryDelayMs)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            TelemetryDelivery.RetryLater(telemetryPolicy.retryDelayMs)
        }
    }

    private sealed interface TelemetryDelivery {
        data object Delivered : TelemetryDelivery
        data object DropPermanent : TelemetryDelivery
        class RetryLater(val backoffMs: Long) : TelemetryDelivery
    }

    private fun scheduleDrainPendingReports(requesterUid: Long) {
        if (isClosed) return
        backgroundScope.launch {
            if (!drainMutex.tryLock()) return@launch
            try {
                val activeUid = resolveActiveRequesterUid(requesterUid)
                if (activeUid <= 0L) return@launch
                val pendingOnline = store.loadPendingOnlineReports()
                for ((uid, _) in pendingOnline) {
                    deliverOnlineReport(activeUid, uid)
                }
                val pendingInvalid = store.loadPendingInvalidReports()
                for ((uid, hash) in pendingInvalid) {
                    deliverInvalidReport(activeUid, uid, hash)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort background drain; remaining entries stay durably queued.
            } finally {
                drainMutex.unlock()
            }
        }
    }

    private suspend fun dispatchAccount(request: DispatchRequest): AcquireResult<PixShaftAccountPayload> {
        if (request.requesterUid <= 0L) return AcquireResult.InvalidRequest
        lastRequesterUid.set(request.requesterUid)

        return try {
            val body = LinkedHashMap<String, Any?>()
            body["uid"] = request.requesterUid
            request.requestId?.let { body["requestId"] = it }
            body["source"] = request.source.id
            body["app"] = request.source.app

            val response = executeAuthenticatedPost(
                requesterUid = request.requesterUid,
                path = "v1/account/nana7mi",
                bodyMap = body,
                extraHeaders = borrowHeaders(request.source),
            )
            when (response.statusCode) {
                404 -> AcquireResult.NoAccount
                429 -> AcquireResult.RateLimited(parseRateLimitInfo(response))
                else -> {
                    if (!response.isSuccessful) {
                        return AcquireResult.HttpFailure(response.statusCode)
                    }
                    parseDispatchResponse(response.body).also {
                        if (it is AcquireResult.Success) {
                            scheduleDrainPendingReports(request.requesterUid)
                            if (telemetryEnabled) scheduleTelemetryFlush(immediate = false)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            AcquireResult.NetworkFailure(io)
        } catch (e: Exception) {
            AcquireResult.InvalidResponse(e)
        }
    }

    private fun parseDispatchResponse(rawBody: String): AcquireResult<PixShaftAccountPayload> {
        val root = try {
            MinimalJson.parseObject(rawBody)
        } catch (e: Exception) {
            return AcquireResult.InvalidResponse(e)
        }
        val uid = MinimalJson.asLong(root["uid"])?.takeIf { it > 0L }
            ?: return AcquireResult.InvalidResponse()
        val accountMap = MinimalJson.asObject(root["account"])
            ?: return AcquireResult.InvalidResponse()
        val updatedAt = MinimalJson.asLong(root["updatedAt"])?.takeIf { it > 0L }
            ?: return AcquireResult.InvalidResponse()
        val expiresAt = MinimalJson.asLong(root["expiresAt"])?.takeIf { it >= updatedAt }
            ?: return AcquireResult.InvalidResponse()
        val expired = MinimalJson.asBoolean(root["expired"])
            ?: return AcquireResult.InvalidResponse()
        val payload = PixShaftAccountPayload.fromWireMap(accountMap, fallbackUid = uid)
            ?: return AcquireResult.InvalidResponse()
        if (payload.isPremium == false) {
            return AcquireResult.NotPremium(uid = uid, payload = payload)
        }
        val borrowed = BorrowedAccount.create(payload) {
            this.uid = uid
            accessToken = payload.accessToken
            refreshToken = payload.refreshToken
            updatedAtMs = updatedAt
            expiresAtMs = expiresAt
            this.expired = expired
            isPremium = payload.isPremium
        }
        return AcquireResult.Success(borrowed)
    }

    private suspend fun executeAuthenticatedPost(
        requesterUid: Long,
        path: String,
        bodyMap: Map<String, Any?>,
        extraHeaders: Map<String, String> = emptyMap(),
    ): PixShaftHttpResponse {
        val tokenResult = ensureAccessToken(requesterUid, failedAccessToken = null)
        val firstToken = when (tokenResult) {
            is AuthOutcome.Token -> tokenResult.accessToken
            is AuthOutcome.HttpError -> return tokenResult.response
        }
        val firstResponse = sendBearerPost(path, firstToken, bodyMap, extraHeaders)
        if (firstResponse.statusCode != 401) {
            return firstResponse
        }
        val retryResult = ensureAccessToken(requesterUid, failedAccessToken = firstToken)
        val freshToken = when (retryResult) {
            is AuthOutcome.Token -> retryResult.accessToken
            is AuthOutcome.HttpError -> return retryResult.response
        }
        return sendBearerPost(path, freshToken, bodyMap, extraHeaders)
    }

    private suspend fun sendBearerPost(
        path: String,
        accessToken: String,
        bodyMap: Map<String, Any?>,
        extraHeaders: Map<String, String>,
    ): PixShaftHttpResponse {
        val request = PixShaftHttpRequest.create {
            method = "POST"
            url = baseUrl + path
            header("Authorization", "Bearer $accessToken")
            header("Accept", "application/json")
            headers(extraHeaders)
            body(MinimalJson.encode(bodyMap))
        }
        return httpTransport.execute(request)
    }

    private suspend fun ensureAccessToken(requesterUid: Long, failedAccessToken: String?): AuthOutcome {
        return authMutex.withLock {
            val now = clock.wallTimeMillis()
            val (deviceId, stored) = withContext(ioDispatcher) {
                store.loadOrCreateDeviceId() to store.loadSession()
            }

            if (stored != null &&
                stored.uid == requesterUid &&
                stored.accessExpiresAtMs - now > ACCESS_REFRESH_LEEWAY_MS &&
                (failedAccessToken == null || stored.accessToken != failedAccessToken)
            ) {
                return@withLock AuthOutcome.Token(stored.accessToken)
            }

            if (stored != null &&
                stored.uid == requesterUid &&
                stored.refreshExpiresAtMs - now > REFRESH_LEEWAY_MS
            ) {
                val attemptId = if (pendingRefreshOldToken == stored.refreshToken && pendingRefreshAttemptId != null) {
                    pendingRefreshAttemptId!!
                } else {
                    UUID.randomUUID().toString().also {
                        pendingRefreshOldToken = stored.refreshToken
                        pendingRefreshAttemptId = it
                    }
                }
                val refreshBody = LinkedHashMap<String, Any?>()
                refreshBody["grant_type"] = "refresh_token"
                refreshBody["refresh_token"] = stored.refreshToken
                refreshBody["device_id"] = deviceId

                val refreshResp = httpTransport.execute(
                    PixShaftHttpRequest.create {
                        method = "POST"
                        url = baseUrl + "v1/borrow/token"
                        header("Authorization", basicAuthHeader)
                        header("Idempotency-Key", attemptId)
                        header("Accept", "application/json")
                        body(MinimalJson.encode(refreshBody))
                    },
                )
                if (refreshResp.isSuccessful) {
                    val refreshed = parseStoredSession(refreshResp.body, requesterUid, now)
                    if (refreshed != null) {
                        withContext(ioDispatcher) { store.saveSession(refreshed) }
                        pendingRefreshOldToken = null
                        pendingRefreshAttemptId = null
                        return@withLock AuthOutcome.Token(refreshed.accessToken)
                    }
                }
                if (refreshResp.statusCode == 400 || refreshResp.statusCode == 401) {
                    // Refresh grant revoked/expired or partner credentials rejected; clear and
                    // re-bootstrap on 400, or propagate 401 invalid_client immediately.
                    withContext(ioDispatcher) { store.clearSession() }
                    pendingRefreshOldToken = null
                    pendingRefreshAttemptId = null
                    if (refreshResp.statusCode == 401) {
                        return@withLock AuthOutcome.HttpError(refreshResp)
                    }
                } else {
                    return@withLock AuthOutcome.HttpError(refreshResp)
                }
            }

            val sessionBody = LinkedHashMap<String, Any?>()
            sessionBody["grant_type"] = "partner_app"
            sessionBody["uid"] = requesterUid
            sessionBody["device_id"] = deviceId

            val sessionResp = httpTransport.execute(
                PixShaftHttpRequest.create {
                    method = "POST"
                    url = baseUrl + "v1/borrow/session"
                    header("Authorization", basicAuthHeader)
                    header("Accept", "application/json")
                    body(MinimalJson.encode(sessionBody))
                },
            )
            if (!sessionResp.isSuccessful) {
                return@withLock AuthOutcome.HttpError(sessionResp)
            }
            val created = parseStoredSession(sessionResp.body, requesterUid, now)
                ?: throw IOException("Malformed /v1/borrow/session response")
            withContext(ioDispatcher) { store.saveSession(created) }
            pendingRefreshOldToken = null
            pendingRefreshAttemptId = null
            AuthOutcome.Token(created.accessToken)
        }
    }

    private fun parseStoredSession(rawBody: String, fallbackUid: Long, nowMs: Long): PixShaftStoredSession? {
        val obj = try {
            MinimalJson.parseObject(rawBody)
        } catch (_: Exception) {
            return null
        }
        val accessToken = MinimalJson.asString(obj["access_token"])?.takeIf { it.isNotBlank() } ?: return null
        val refreshToken = MinimalJson.asString(obj["refresh_token"])?.takeIf { it.isNotBlank() } ?: return null
        val uid = MinimalJson.asLong(obj["uid"])?.takeIf { it > 0L } ?: fallbackUid
        val accessExpiresAt = MinimalJson.asLong(obj["access_expires_at"])
            ?: MinimalJson.asLong(obj["expires_in"])?.let { nowMs + it * 1_000L }
            ?: (nowMs + 10L * 60_000L)
        val refreshExpiresAt = MinimalJson.asLong(obj["refresh_expires_at"])
            ?: MinimalJson.asLong(obj["refresh_expires_in"])?.let { nowMs + it * 1_000L }
            ?: (nowMs + 30L * 86_400_000L)
        val app = MinimalJson.asString(obj["app"])
        return PixShaftStoredSession(
            uid = uid,
            accessToken = accessToken,
            accessExpiresAtMs = accessExpiresAt,
            refreshToken = refreshToken,
            refreshExpiresAtMs = refreshExpiresAt,
            app = app,
        )
    }

    private suspend fun resolveActiveRequesterUid(explicitUid: Long): Long {
        if (explicitUid > 0L) return explicitUid
        val last = lastRequesterUid.get()
        if (last > 0L) return last
        return withContext(ioDispatcher) { store.loadSession()?.uid ?: 0L }
    }

    private suspend fun deliverOnlineReport(requesterUid: Long, borrowedUid: Long): ReportDeliveryOutcome {
        val payload = withContext(ioDispatcher) { store.loadPendingOnlineReports()[borrowedUid] }
            ?: return ReportDeliveryOutcome.QUEUED
        return try {
            val body = LinkedHashMap<String, Any?>()
            body["uid"] = borrowedUid
            body["account"] = payload.toWireMap()
            val response = executeAuthenticatedPost(
                requesterUid = requesterUid,
                path = "v1/account/online",
                bodyMap = body,
            )
            when {
                response.isSuccessful -> {
                    withContext(ioDispatcher) {
                        if (store.loadPendingOnlineReports()[borrowedUid] == payload) {
                            store.removePendingOnlineReport(borrowedUid)
                        }
                    }
                    ReportDeliveryOutcome.DELIVERED
                }
                response.statusCode in 400..499 && response.statusCode != 408 && response.statusCode != 429 -> {
                    withContext(ioDispatcher) {
                        if (store.loadPendingOnlineReports()[borrowedUid] == payload) {
                            store.removePendingOnlineReport(borrowedUid)
                        }
                    }
                    ReportDeliveryOutcome.FAILED
                }
                else -> ReportDeliveryOutcome.QUEUED
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            ReportDeliveryOutcome.QUEUED
        }
    }

    private suspend fun deliverInvalidReport(
        requesterUid: Long,
        borrowedUid: Long,
        refreshTokenHash: String,
    ): Boolean {
        return try {
            val body = LinkedHashMap<String, Any?>()
            body["uid"] = borrowedUid
            body["refreshTokenHash"] = refreshTokenHash
            val response = executeAuthenticatedPost(
                requesterUid = requesterUid,
                path = "v1/account/nana7mi/invalid",
                bodyMap = body,
            )
            when {
                response.isSuccessful -> {
                    withContext(ioDispatcher) {
                        if (store.loadPendingInvalidReports()[borrowedUid] == refreshTokenHash) {
                            store.removePendingInvalidReport(borrowedUid)
                        }
                    }
                    true
                }
                response.statusCode in 400..499 && response.statusCode != 408 && response.statusCode != 429 -> {
                    withContext(ioDispatcher) {
                        if (store.loadPendingInvalidReports()[borrowedUid] == refreshTokenHash) {
                            store.removePendingInvalidReport(borrowedUid)
                        }
                    }
                    true
                }
                else -> false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    private inner class PartnerAccountReportStore : AccountReportStore<PixShaftAccountPayload> {
        override suspend fun persistOnline(uid: Long, payload: PixShaftAccountPayload): Boolean =
            withContext(ioDispatcher) { store.savePendingOnlineReport(uid, payload) }

        override suspend fun attemptOnline(uid: Long): ReportDeliveryOutcome {
            val requesterUid = resolveActiveRequesterUid(0L)
            if (requesterUid <= 0L) return ReportDeliveryOutcome.QUEUED
            return deliverOnlineReport(requesterUid, uid)
        }

        override suspend fun persistInvalidRefreshToken(uid: Long, refreshToken: String): Boolean {
            if (uid <= 0L || refreshToken.isBlank()) return false
            val hash = CryptoCompat.sha256Hex(refreshToken)
            val persisted = withContext(ioDispatcher) { store.savePendingInvalidReport(uid, hash) }
            if (persisted) {
                // Deliver asynchronously off the NonCancellable persist path so slow networks
                // can never stall the serial coordinator or defeat coroutine cancellation.
                scheduleDrainPendingReports(0L)
            }
            return persisted
        }
    }

    private sealed interface AuthOutcome {
        class Token(val accessToken: String) : AuthOutcome
        class HttpError(val response: PixShaftHttpResponse) : AuthOutcome
    }

    public companion object {
        private const val ACCESS_REFRESH_LEEWAY_MS: Long = 30_000L
        private const val REFRESH_LEEWAY_MS: Long = 60_000L

        @JvmStatic
        public fun builder(): PixShaftBorrowConfig.Builder = PixShaftBorrowConfig.builder()

        /** Kotlin DSL factory creating a ready-to-use [PixShaftBorrowClient]. */
        public inline fun create(block: PixShaftBorrowConfig.Builder.() -> Unit): PixShaftBorrowClient =
            PixShaftBorrowClient(PixShaftBorrowConfig.create(block))

        private fun borrowHeaders(source: BorrowSource): Map<String, String> = mapOf(
            BorrowSource.HEADER_SOURCE to source.id,
            BorrowSource.HEADER_APP to source.app,
        )

        private fun parseRateLimitInfo(response: PixShaftHttpResponse): RateLimitInfo {
            val headerRetry = response.header("Retry-After")?.trim()?.toLongOrNull()
            val obj = try {
                if (response.body.isNotBlank()) MinimalJson.parseObject(response.body) else null
            } catch (_: Exception) {
                null
            }
            val scope = MinimalJson.asString(obj?.get("scope"))
            val bodyRetry = MinimalJson.asLong(obj?.get("retryAfterSeconds"))
            val serverTime = MinimalJson.asLong(obj?.get("serverTime"))
            var resetsAt = MinimalJson.asLong(obj?.get("resetsAt"))
            if (resetsAt == null && scope != null) {
                val quotas = MinimalJson.asList(obj?.get("quotas"))
                if (quotas != null) {
                    for (item in quotas) {
                        val q = MinimalJson.asObject(item) ?: continue
                        if (MinimalJson.asString(q["scope"]) == scope) {
                            resetsAt = MinimalJson.asLong(q["resetsAt"])
                            break
                        }
                    }
                }
            }
            return RateLimitInfo.create {
                retryAfterSeconds = bodyRetry ?: headerRetry
                this.scope = scope
                resetsAtMs = resetsAt
                serverTimeMs = serverTime
            }
        }

        private fun parseQuotaSnapshot(rawBody: String): PixShaftQuotaSnapshot? {
            val root = try {
                MinimalJson.parseObject(rawBody)
            } catch (_: Exception) {
                return null
            }
            val uid = MinimalJson.asLong(root["uid"])?.takeIf { it > 0L } ?: return null
            val serverTime = MinimalJson.asLong(root["serverTime"]) ?: return null
            val planObj = MinimalJson.asObject(root["plan"])
            val plan = if (planObj != null) {
                val key = MinimalJson.asString(planObj["key"])
                val label = MinimalJson.asString(planObj["label"])
                val mult = MinimalJson.asInt(planObj["multiplier"])
                if (key != null && label != null && mult != null) {
                    PixShaftPlanInfo(
                        key = key,
                        label = label,
                        multiplier = mult,
                        expiresAtMs = MinimalJson.asLong(planObj["expiresAt"]),
                        source = MinimalJson.asString(planObj["source"]),
                    )
                } else {
                    null
                }
            } else {
                null
            }
            val rawQuotas = MinimalJson.asList(root["quotas"]) ?: emptyList()
            val quotas = ArrayList<PixShaftQuotaBucket>(rawQuotas.size)
            for (item in rawQuotas) {
                val q = MinimalJson.asObject(item) ?: continue
                val key = MinimalJson.asString(q["key"]) ?: continue
                val scope = MinimalJson.asString(q["scope"]) ?: continue
                val windowHours = MinimalJson.asInt(q["windowHours"]) ?: continue
                val used = MinimalJson.asDouble(q["used"]) ?: continue
                val max = MinimalJson.asInt(q["max"]) ?: continue
                quotas.add(
                    PixShaftQuotaBucket(
                        key = key,
                        scope = scope,
                        windowHours = windowHours,
                        used = used,
                        max = max,
                        remaining = MinimalJson.asDouble(q["remaining"]),
                        resetsAtMs = MinimalJson.asLong(q["resetsAt"]),
                    ),
                )
            }
            return PixShaftQuotaSnapshot(
                uid = uid,
                serverTimeMs = serverTime,
                plan = plan,
                quotas = quotas,
            )
        }
    }
}
