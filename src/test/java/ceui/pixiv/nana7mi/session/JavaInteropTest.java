package ceui.pixiv.nana7mi.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

/**
 * Verifies Java callers have clean, ergonomic, zero-Kotlin-ceremony access to the SDK's builders,
 * policies, models, observer composition, and engine lifecycle.
 */
public class JavaInteropTest {

    @Test
    public void buildersAndPoliciesAreIdiomaticFromJava() {
        NetworkRetryPolicy retryPolicy = NetworkRetryPolicy.builder()
                .totalBudgetMs(10_000L)
                .retryDelayMs(100L)
                .minRetryWindowMs(500L)
                .maxRetries(2)
                .build();
        assertEquals(10_000L, retryPolicy.getTotalBudgetMs());
        assertEquals(2, retryPolicy.getMaxRetries());

        BorrowedAccount<String> account = BorrowedAccount.builder("host-dto")
                .uid(102L)
                .accessToken("secret-at")
                .refreshToken("secret-rt")
                .updatedAtMs(1_000L)
                .expiresAtMs(5_000L)
                .isPremium(true)
                .build();
        assertEquals("Bearer secret-at", account.authorizationHeader());
        assertFalse(account.toString().contains("secret-at"));

        RateLimitInfo limit = RateLimitInfo.builder()
                .scope("uid_5h")
                .resetsAtMs(2_000L)
                .serverTimeMs(1_000L)
                .build();
        assertTrue(limit.matchesScope(Collections.singleton("uid_5h")));
        assertEquals(Long.valueOf(1_000L), limit.remainingResetMs());

        assertEquals(Boolean.TRUE, MembershipPolicy.attribute(102L, 102L, true));
        assertNull(MembershipPolicy.attribute(999L, 102L, false));
        assertEquals(Boolean.TRUE, MembershipPolicy.merge(true, null));

        SessionObserver observer = SessionObserver.composite(SessionObserver.NO_OP, event -> {});
        assertNotNull(observer);

        BorrowSource source = BorrowSource.of("pixiv-viewer-app");
        assertEquals("pixiv-viewer-app", source.getId());
        assertEquals("pixiv-viewer-app", source.getApp());
        assertEquals("shaft", BorrowSource.SHAFT_GITHUB_RELEASE.getApp());
        assertEquals("shaft-github-release", BorrowSource.SHAFT_GITHUB_RELEASE.getId());

        DispatchRequest dispatchRequest = DispatchRequest.builder()
                .requesterUid(42L)
                .requestId("req-1")
                .source(BorrowSource.SHAFT_GITHUB_RELEASE)
                .build();
        assertEquals(42L, dispatchRequest.getRequesterUid());
        assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, dispatchRequest.getSource());

        CacheLookupRequest lookupRequest = CacheLookupRequest.builder()
                .requesterUid(42L)
                .requestId("req-1")
                .source(BorrowSource.SHAFT_GITHUB_RELEASE)
                .page(SearchCachePage.FIRST)
                .bypassCache(true)
                .build();
        assertEquals(42L, lookupRequest.getRequesterUid());
        assertEquals(SearchCachePage.FIRST, lookupRequest.getPage());
        assertTrue(lookupRequest.getBypassCache());

        CacheStoreRequest<String> storeRequest = CacheStoreRequest.builder("page-1")
                .requesterUid(42L)
                .requestId("req-1")
                .source(BorrowSource.SHAFT_GITHUB_RELEASE)
                .page(SearchCachePage.FIRST)
                .bypassCache(true)
                .build();
        assertEquals("page-1", storeRequest.getValue());
        assertEquals("req-1", storeRequest.getRequestId());
        assertTrue(storeRequest.getBypassCache());

        SearchCacheFillReceipt receipt = SearchCacheFillReceipt.of(42L, "secret-receipt");
        assertTrue(receipt.matchesRequester(42L));
        assertFalse(receipt.matchesRequester(99L));
        assertFalse(receipt.toString().contains("secret-receipt"));
        assertNull(SearchCacheFillReceipt.ofOrNull(0L, "secret-receipt"));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("word", "pixiv");
        params.put("sort", PixivSearchSorts.POPULAR_DESC);
        String key = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, params);
        assertEquals(64, key.length());
        assertEquals(
                SearchCacheProtocol.MAX_AGE_STABLE_MS,
                SearchCacheProtocol.maxAgeMsFor(PixivSearchSorts.POPULAR_DESC, null, null, LocalDate.of(2026, 9, 28))
        );
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl("https://app-api.pixiv.net/v1/search/illust?offset=30"));
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://attacker.example/steal"));

        SearchCacheFillReceiptStore receiptStore = new SearchCacheFillReceiptStore();
        assertTrue(receiptStore.record(42L, SearchCacheKind.ILLUST, key, "receipt-1"));
        assertEquals("receipt-1", receiptStore.consume(42L, SearchCacheKind.ILLUST, key));
        assertNull(receiptStore.consume(42L, SearchCacheKind.ILLUST, key));

        SearchRouteDecision route = PixivSearchRouting.decide(false, PixivSearchSorts.POPULAR_DESC, null, null, true);

        BorrowTelemetryPolicy telemetryPolicy = BorrowTelemetryPolicy.builder()
                .flushIntervalMs(15_000L)
                .flushThresholdEvents(10)
                .maxBatchEvents(25)
                .maxStoredEvents(100)
                .retryDelayMs(5_000L)
                .logoutFlushTimeoutMs(1_000L)
                .build();
        assertEquals(15_000L, telemetryPolicy.getFlushIntervalMs());
        assertEquals(25, telemetryPolicy.getMaxBatchEvents());

        BorrowTelemetryErrorClassifier errorClassifier = BorrowTelemetryErrorClassifier.create(
                error -> (error instanceof IllegalStateException) ? 503 : null
        );
        BorrowTelemetryErrorInfo errInfo = errorClassifier.classify(new IllegalStateException("down"));
        assertEquals("http", errInfo.getErrorType());
        assertEquals(Integer.valueOf(503), errInfo.getHttpStatus());
        assertEquals("http_503", errInfo.getDefaultReason());

        PixShaftBorrowConfig telemetryBorrowConfig = PixShaftBorrowConfig.builder()
                .clientId("ps_java_client")
                .clientSecret("java-secret-0123456789")
                .borrowSource("java-app", "release")
                .appVersion("2.0.0")
                .appChannel("github")
                .telemetryEnabled(true)
                .telemetryErrorClassifier(errorClassifier)
                .telemetryPolicy(telemetryPolicy)
                .build();
        assertEquals("2.0.0", telemetryBorrowConfig.getAppVersion());
        assertEquals("github", telemetryBorrowConfig.getAppChannel());
        assertTrue(telemetryBorrowConfig.getTelemetryEnabled());
        assertEquals(new SearchRouteDecision.BorrowedOfficial(BorrowFallbackTarget.POPULAR_PREVIEW), route);
        assertTrue(PixivOAuthFailureMatcher.isAccessTokenExpired(400, PixivOAuthFailureMatcher.OAUTH_PROCESS_ERROR));
        assertFalse(PixivOAuthFailureMatcher.isAccessTokenExpired(401, PixivOAuthFailureMatcher.OAUTH_PROCESS_ERROR));

        InMemoryAccountReportStore<String> store = new InMemoryAccountReportStore<>();
        Nana7miSessionConfig<String> config = Nana7miSessionConfig.<String>builder()
                .borrowSource(BorrowSource.SHAFT_GITHUB_RELEASE)
                .dispatcher((request, cont) -> AcquireResult.NoAccount.INSTANCE)
                .tokenRefresher((uid, rt, cont) -> new TokenRefreshOutcome.Failed(new RuntimeException()))
                .payloadUpdater((prev, tokens, premium) -> prev)
                .reportStore(store)
                .retryPolicy(retryPolicy)
                .accessPolicy(SessionAccessPolicy.ALWAYS_ALLOWED)
                .clock(SessionClock.SYSTEM)
                .requestIdGenerator(RequestIdGenerator.UUID)
                .observer(observer)
                .build();

        try (Nana7miSessionEngine<String> engine = new Nana7miSessionEngine<>(config)) {
            assertFalse(engine.isClosed());
            assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, engine.getBorrowSource());
            BorrowedSession<String> session = engine.newSession();
            assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, session.getBorrowSource());
            assertEquals(BorrowedSessionState.Idle.INSTANCE, session.getState());
        }

        PixShaftBorrowConfig borrowConfig = PixShaftBorrowClient.builder()
                .clientId("ps_demo_client")
                .clientSecret("demo-secret-0123456789")
                .borrowSource("pexiov", "release")
                .sessionStore(PixShaftSessionStore.inMemory())
                .build();
        assertFalse(borrowConfig.toString().contains("demo-secret-0123456789"));
        try (PixShaftBorrowClient borrowClient = new PixShaftBorrowClient(borrowConfig)) {
            assertFalse(borrowClient.isClosed());
            assertEquals("pexiov", borrowClient.getBorrowSource().getApp());
            assertEquals("pexiov-release", borrowClient.getBorrowSource().getId());
            assertNotNull(borrowClient.newSession());
        }
    }

    @Test
    public void hooksExposeRealJvmDefaultMethodsAndPreserveDefaultImplsForBinaryCompat() throws Exception {
        Method firstHookMethod = FirstPageHooks.class.getMethod("onBorrowedPageResult", boolean.class);
        assertTrue(firstHookMethod.isDefault());
        assertFalse(Modifier.isAbstract(firstHookMethod.getModifiers()));

        Method nextHookMethod = NextPageHooks.class.getMethod("onBorrowedPageResult", boolean.class);
        assertTrue(nextHookMethod.isDefault());
        assertFalse(Modifier.isAbstract(nextHookMethod.getModifiers()));

        // DefaultImpls must stay present for classes compiled against 3.0.0.
        assertNotNull(Class.forName("ceui.pixiv.nana7mi.session.FirstPageHooks$DefaultImpls"));
        assertNotNull(Class.forName("ceui.pixiv.nana7mi.session.NextPageHooks$DefaultImpls"));

        // Java callers can override only the hook callback they care about without stubbing suspend methods.
        AtomicBoolean observedFirst = new AtomicBoolean(false);
        FirstPageHooks javaFirstHooks = new FirstPageHooks() {
            @Override
            public void onBorrowedPageResult(boolean fromCache) {
                observedFirst.set(fromCache);
            }
        };
        javaFirstHooks.onBorrowedPageResult(true);
        assertTrue(observedFirst.get());

        AtomicBoolean observedNext = new AtomicBoolean(true);
        NextPageHooks javaNextHooks = new NextPageHooks() {
            @Override
            public void onBorrowedPageResult(boolean fromCache) {
                observedNext.set(fromCache);
            }
        };
        javaNextHooks.onBorrowedPageResult(false);
        assertFalse(observedNext.get());
    }
}
