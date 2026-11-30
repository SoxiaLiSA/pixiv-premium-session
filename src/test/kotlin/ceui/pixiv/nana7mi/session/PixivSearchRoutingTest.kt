package ceui.pixiv.nana7mi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PixivSearchRoutingTest {

    @Test
    fun `explicit popular_preview always routes to PopularPreview without borrowing`() {
        val expected = SearchRouteDecision.PopularPreview(PopularPreviewReason.SELECTED_PREVIEW)

        assertEquals(
            expected,
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.POPULAR_PREVIEW,
                bookmarkMin = 1000,
                borrowingEnabled = true,
            ),
        )
        assertEquals(
            expected,
            PixivSearchRouting.decide(
                isPremium = true,
                sortType = PixivSearchSorts.POPULAR_PREVIEW,
                borrowingEnabled = true,
            ),
        )
        assertEquals(
            expected,
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.POPULAR_PREVIEW,
                borrowingEnabled = false,
            ),
        )
    }

    @Test
    fun `premium users always run PlainSearch for non-preview sorts`() {
        assertEquals(
            SearchRouteDecision.PlainSearch,
            PixivSearchRouting.decide(
                isPremium = true,
                sortType = PixivSearchSorts.POPULAR_DESC,
                bookmarkMin = 5000,
                borrowingEnabled = true,
            ),
        )
        assertEquals(
            SearchRouteDecision.PlainSearch,
            PixivSearchRouting.decide(
                isPremium = true,
                sortType = PixivSearchSorts.POPULAR_MALE_DESC,
                borrowingEnabled = false,
            ),
        )
    }

    @Test
    fun `non-premium popular sorts borrow with PopularPreview fallback when enabled, or fall to remote_disabled preview`() {
        for (sort in listOf(
            PixivSearchSorts.POPULAR_DESC,
            PixivSearchSorts.POPULAR_MALE_DESC,
            PixivSearchSorts.POPULAR_FEMALE_DESC,
        )) {
            assertTrue(PixivSearchSorts.isPopularSort(sort))
            assertEquals(
                SearchRouteDecision.BorrowedOfficial(BorrowFallbackTarget.POPULAR_PREVIEW),
                PixivSearchRouting.decide(
                    isPremium = false,
                    sortType = sort,
                    borrowingEnabled = true,
                ),
            )
            assertEquals(
                SearchRouteDecision.PopularPreview(PopularPreviewReason.REMOTE_DISABLED),
                PixivSearchRouting.decide(
                    isPremium = false,
                    sortType = sort,
                    borrowingEnabled = false,
                ),
            )
        }
    }

    @Test
    fun `non-premium bookmark range on date sort borrows with PlainSearch fallback and never degrades to preview`() {
        assertEquals(
            SearchRouteDecision.BorrowedOfficial(BorrowFallbackTarget.PLAIN_SEARCH),
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.DATE_DESC,
                bookmarkMin = 1000,
                borrowingEnabled = true,
            ),
        )
        assertEquals(
            SearchRouteDecision.BorrowedOfficial(BorrowFallbackTarget.PLAIN_SEARCH),
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.DATE_ASC,
                bookmarkMax = 500,
                borrowingEnabled = true,
            ),
        )
        // When borrowing is remotely disabled, date sort with bookmark filter stays PlainSearch (never preview)
        assertEquals(
            SearchRouteDecision.PlainSearch,
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.DATE_DESC,
                bookmarkMin = 1000,
                borrowingEnabled = false,
            ),
        )
    }

    @Test
    fun `plain date searches without positive bookmark bounds stay PlainSearch`() {
        assertFalse(PixivSearchSorts.isPopularSort(PixivSearchSorts.DATE_DESC))
        assertFalse(PixivSearchSorts.isPopularSort(PixivSearchSorts.POPULAR_PREVIEW))
        assertFalse(PixivSearchSorts.isPopularSort(null))

        assertEquals(
            SearchRouteDecision.PlainSearch,
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = PixivSearchSorts.DATE_DESC,
                bookmarkMin = 0,
                bookmarkMax = 0,
                borrowingEnabled = true,
            ),
        )
        assertEquals(
            SearchRouteDecision.PlainSearch,
            PixivSearchRouting.decide(
                isPremium = false,
                sortType = null,
                borrowingEnabled = true,
            ),
        )
    }
}
