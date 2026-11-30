package ceui.pixiv.nana7mi.session

import java.time.LocalDate
import java.util.LinkedHashMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchCacheProtocolTest {

    @Test
    fun `firstPageKey is deterministic and matches canonical v1 sha256 format`() {
        val params = listOf("word" to "原神", "sort" to "popular_desc", "bookmark_num_min" to 1000)
        val a = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, params)
        val b = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, params)
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))

        val orderedMap = LinkedHashMap<String, Any?>().apply {
            put("word", "原神")
            put("sort", "popular_desc")
            put("bookmark_num_min", 1000)
        }
        assertEquals(a, SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, orderedMap))
    }

    @Test
    fun `any differing parameter, kind, or page cursor yields a different key`() {
        val base = listOf("word" to "原神", "sort" to "popular_desc", "search_ai_type" to 0)
        val key = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, base)

        assertNotEquals(
            key,
            SearchCacheProtocol.firstPageKey(
                SearchCacheKind.ILLUST,
                base.map { if (it.first == "search_ai_type") it.first to 1 else it },
            ),
        )
        assertNotEquals(
            key,
            SearchCacheProtocol.firstPageKey(
                SearchCacheKind.ILLUST,
                base.map { if (it.first == "sort") it.first to "date_desc" else it },
            ),
        )
        assertNotEquals(key, SearchCacheProtocol.firstPageKey(SearchCacheKind.NOVEL, base))
        assertNotEquals(
            key,
            SearchCacheProtocol.nextPageKey(
                SearchCacheKind.ILLUST,
                "https://app-api.pixiv.net/v1/search/illust?word=原神&offset=30",
            ),
        )
    }

    @Test
    fun `null parameters are omitted, empty strings are preserved, and delimiter smuggling cannot collide`() {
        val absent = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "a", "tool" to null),
        )
        val empty = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "a", "tool" to ""),
        )
        assertNotEquals(absent, empty)

        val smuggled = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "a|tool=x"),
        )
        val honest = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "a", "tool" to "x"),
        )
        assertNotEquals(smuggled, honest)
    }

    @Test
    fun `popular sort tolerance shrinks as date window approaches today`() {
        val today = LocalDate.of(2026, 9, 28)
        val hour = 3_600_000L
        fun popular(start: String?, end: String?, sort: String = PixivSearchSorts.POPULAR_DESC) =
            SearchCacheProtocol.maxAgeMsFor(sort, start, end, today)

        assertEquals(7 * 24 * hour, popular(null, null))
        assertEquals(7 * 24 * hour, popular(null, null, sort = PixivSearchSorts.POPULAR_MALE_DESC))
        assertEquals(7 * 24 * hour, popular(null, null, sort = PixivSearchSorts.POPULAR_FEMALE_DESC))
        assertEquals(7 * 24 * hour, popular(null, "2026-09-28"))

        // Last 24h / week / month / half-year / year / older
        assertEquals(30 * 60_000L, popular("2026-09-27", "2026-09-28"))
        assertEquals(30 * 60_000L, popular("2026-09-28", "2026-09-28"))
        assertEquals(2 * hour, popular("2026-09-21", "2026-09-28"))
        assertEquals(12 * hour, popular("2026-08-28", "2026-09-28"))
        assertEquals(24 * hour, popular("2026-03-28", "2026-09-28"))
        assertEquals(24 * hour, popular("2025-09-28", "2026-09-28"))
        assertEquals(7 * 24 * hour, popular("2020-01-01", "2026-09-28"))
        assertEquals(7 * 24 * hour, popular("2026-08-01", "2026-08-10"))
        assertEquals(2 * hour, popular("2026-09-22", "2026-09-24"))

        // Unparsable dates fail closed
        assertEquals(30 * 60_000L, popular("garbage", "2026-09-28"))
        assertEquals(30 * 60_000L, popular(null, "garbage"))
    }

    @Test
    fun `date sorts stay fresh unless the whole window ended over a week ago`() {
        val today = LocalDate.of(2026, 9, 28)
        val fresh = SearchCacheProtocol.MAX_AGE_FRESH_MS

        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor(PixivSearchSorts.DATE_DESC, null, null, today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor(PixivSearchSorts.DATE_ASC, "2020-01-01", null, today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor(PixivSearchSorts.DATE_DESC, "2026-09-01", "2026-09-21", today))
        assertEquals(24 * 3_600_000L, SearchCacheProtocol.maxAgeMsFor(PixivSearchSorts.DATE_DESC, "2026-09-01", "2026-09-20", today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor(null, null, null, today))
    }

    @Test
    fun `isSafePixivNextUrl accepts only trusted Pixiv HTTPS URLs and blocks token theft vectors`() {
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl(null))
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl(""))
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl("   "))
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl("https://app-api.pixiv.net/v1/search/illust?offset=30"))
        assertTrue(SearchCacheProtocol.isSafePixivNextUrl("HTTPS://APP-API.PIXIV.NET:443/v1/search/novel?offset=30"))

        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("http://app-api.pixiv.net/v1/search/illust?offset=30"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://attacker.example/steal"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://app-api.pixiv.net.attacker.example/steal"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://user@app-api.pixiv.net/v1/search/illust"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://app-api.pixiv.net/v1/search/illust#frag"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("https://app-api.pixiv.net:8443/v1/search/illust"))
        assertFalse(SearchCacheProtocol.isSafePixivNextUrl("not a valid uri :::"))

        // Custom allowlist support
        assertTrue(
            SearchCacheProtocol.isSafeNextUrl(
                "https://proxy.example.com/v1/search/illust?offset=30",
                setOf("proxy.example.com"),
            ),
        )
        assertFalse(
            SearchCacheProtocol.isSafeNextUrl(
                "https://app-api.pixiv.net/v1/search/illust?offset=30",
                emptySet(),
            ),
        )
    }

    @Test
    fun `SearchCacheFillReceiptStore coordinates one-time tokens, invalidation, and bounded capacity`() {
        val store = SearchCacheFillReceiptStore(maxPending = 2)

        assertFalse(store.record(0L, SearchCacheKind.ILLUST, "k1", "tok1"))
        assertFalse(store.record(42L, SearchCacheKind.ILLUST, "", "tok1"))
        assertFalse(store.record(42L, SearchCacheKind.ILLUST, "k1", "   "))
        assertEquals(0, store.size)

        assertTrue(store.record(42L, SearchCacheKind.ILLUST, "k1", "tok1"))
        assertEquals(1, store.size)
        // Updating the same key does not clear other entries
        assertTrue(store.record(42L, SearchCacheKind.ILLUST, "k2", "tok2"))
        assertTrue(store.record(42L, SearchCacheKind.ILLUST, "k1", "tok1-new"))
        assertEquals(2, store.size)

        // Invalidate drops only the matching entry
        store.invalidate(42L, SearchCacheKind.ILLUST, "k2")
        assertNull(store.consume(42L, SearchCacheKind.ILLUST, "k2"))
        assertEquals("tok1-new", store.consume(42L, SearchCacheKind.ILLUST, "k1"))
        // Consumed receipts cannot be replayed
        assertNull(store.consume(42L, SearchCacheKind.ILLUST, "k1"))

        // Capacity overflow clears stale entries before storing new receipt
        assertTrue(store.record(42L, SearchCacheKind.ILLUST, "a", "ta"))
        assertTrue(store.record(42L, SearchCacheKind.NOVEL, "b", "tb"))
        assertTrue(store.record(42L, SearchCacheKind.ILLUST, "c", "tc"))
        assertEquals(1, store.size)
        assertNull(store.consume(42L, SearchCacheKind.ILLUST, "a"))
        assertEquals("tc", store.consume(42L, SearchCacheKind.ILLUST, "c"))
    }

    @Test
    fun `CacheLookupRequest and CacheStoreRequest preserve value semantics and builders`() {
        val lookup = CacheLookupRequest.create {
            requesterUid = 77L
            requestId = "req-1"
            source = BorrowSource.SHAFT_GITHUB_RELEASE
            page = SearchCachePage.NEXT
        }
        assertFalse(lookup.bypassCache)
        val rebuilt = lookup.newBuilder().requestId("req-2").bypassCache(true).build()
        assertEquals(77L, lookup.requesterUid)
        assertEquals("req-1", lookup.requestId)
        assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, lookup.source)
        assertEquals(SearchCachePage.NEXT, lookup.page)
        assertEquals("req-2", rebuilt.requestId)
        assertTrue(rebuilt.bypassCache)
        assertNotEquals(lookup, rebuilt)

        val storeReq = CacheStoreRequest.create("payload") {
            requesterUid = 77L
            requestId = "req-1"
            source = BorrowSource.SHAFT_GITHUB_RELEASE
            page = SearchCachePage.FIRST
            bypassCache = true
        }
        assertEquals("payload", storeReq.value)
        assertEquals(77L, storeReq.requesterUid)
        assertEquals("req-1", storeReq.requestId)
        assertEquals(SearchCachePage.FIRST, storeReq.page)
        assertTrue(storeReq.bypassCache)
        assertFalse(storeReq.toString().contains("payload"))
        val rebuiltStore = storeReq.newBuilder("payload-2").build()
        assertEquals("payload-2", rebuiltStore.value)
        assertEquals("req-1", rebuiltStore.requestId)
        assertTrue(rebuiltStore.bypassCache)
    }

    @Test
    fun `SearchCacheFillReceipt validates inputs, checks requester ownership, and redacts token`() {
        assertNull(SearchCacheFillReceipt.ofOrNull(0L, "tok"))
        assertNull(SearchCacheFillReceipt.ofOrNull(-1L, "tok"))
        assertNull(SearchCacheFillReceipt.ofOrNull(42L, null))
        assertNull(SearchCacheFillReceipt.ofOrNull(42L, "   "))

        val receipt = SearchCacheFillReceipt.of(42L, "secret-store-token")
        assertEquals(42L, receipt.requesterUid)
        assertEquals("secret-store-token", receipt.token)
        assertTrue(receipt.matchesRequester(42L))
        assertFalse(receipt.matchesRequester(99L))
        assertFalse(receipt.matchesRequester(0L))
        assertFalse(receipt.toString().contains("secret-store-token"))
        assertTrue(receipt.toString().contains("<redacted>"))
        assertEquals(receipt, SearchCacheFillReceipt.ofOrNull(42L, "secret-store-token"))
    }
}
