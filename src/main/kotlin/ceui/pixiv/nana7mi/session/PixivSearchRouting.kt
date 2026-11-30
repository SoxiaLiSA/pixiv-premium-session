package ceui.pixiv.nana7mi.session

/**
 * Canonical Pixiv search sort wire values relevant to premium borrowing and cache freshness.
 */
public object PixivSearchSorts {
    public const val POPULAR_DESC: String = "popular_desc"
    public const val POPULAR_MALE_DESC: String = "popular_male_desc"
    public const val POPULAR_FEMALE_DESC: String = "popular_female_desc"
    public const val POPULAR_PREVIEW: String = "popular_preview"
    public const val DATE_DESC: String = "date_desc"
    public const val DATE_ASC: String = "date_asc"

    /** Returns `true` if [sortType] is one of Pixiv's premium-only popularity sorts. */
    @JvmStatic
    public fun isPopularSort(sortType: String?): Boolean =
        sortType == POPULAR_DESC ||
            sortType == POPULAR_MALE_DESC ||
            sortType == POPULAR_FEMALE_DESC
}

/** Target endpoint when a borrowed first-page search fails or cannot proceed. */
public enum class BorrowFallbackTarget(public val wire: String) {
    /** Popular-preview endpoint (preserves popularity intent when a premium sort was requested). */
    POPULAR_PREVIEW("popular_preview"),

    /** Standard own-account search (preserves date sort when only bookmark range needed borrowing). */
    PLAIN_SEARCH("plain_search"),
}

/** Reason a search routed directly to Pixiv's popular-preview endpoint without borrowing. */
public enum class PopularPreviewReason(public val wire: String) {
    /** Caller explicitly chose the `popular_preview` sort option. */
    SELECTED_PREVIEW("selected_preview"),

    /** Non-premium caller requested a premium popularity sort while borrowing is disabled. */
    REMOTE_DISABLED("remote_disabled"),
}

/**
 * Resolved execution route for a Pixiv first-page search request.
 */
public sealed interface SearchRouteDecision {

    /** Execute with the caller's own account on the regular search endpoint (no borrowing). */
    public data object PlainSearch : SearchRouteDecision

    /** Execute with the caller's own account on the popular-preview endpoint (no borrowing). */
    public class PopularPreview(
        public val reason: PopularPreviewReason,
    ) : SearchRouteDecision {
        override fun equals(other: Any?): Boolean = other is PopularPreview && reason == other.reason
        override fun hashCode(): Int = reason.hashCode()
        override fun toString(): String = "SearchRouteDecision.PopularPreview(reason=$reason)"
    }

    /**
     * Borrow a premium account to execute the official search endpoint, falling back to
     * [fallbackTarget] if borrowing or first-page renewal fails.
     */
    public class BorrowedOfficial(
        public val fallbackTarget: BorrowFallbackTarget,
    ) : SearchRouteDecision {
        override fun equals(other: Any?): Boolean =
            other is BorrowedOfficial && fallbackTarget == other.fallbackTarget

        override fun hashCode(): Int = fallbackTarget.hashCode()
        override fun toString(): String = "SearchRouteDecision.BorrowedOfficial(fallbackTarget=$fallbackTarget)"
    }
}

/**
 * Pure domain decision rules determining whether a Pixiv search should run directly on the
 * caller's own account, route to `popular-preview`, or borrow a premium account (and which
 * fallback preserves sort semantics if borrowing fails).
 */
public object PixivSearchRouting {

    /**
     * Resolves the first-page route for a Pixiv illust or novel search:
     *
     * 1. Explicit [PixivSearchSorts.POPULAR_PREVIEW] always routes to [SearchRouteDecision.PopularPreview]
     *    (`SELECTED_PREVIEW`) and never consumes borrow quota (the official search endpoint rejects
     *    `popular_preview` with HTTP 400).
     * 2. Premium members ([isPremium] == `true`) always execute directly via [SearchRouteDecision.PlainSearch].
     * 3. Non-premium requests with a premium popularity sort fall back to [SearchRouteDecision.PopularPreview]
     *    (`REMOTE_DISABLED`) when [borrowingEnabled] is `false`, preventing HTTP 400 on own-account calls.
     * 4. Non-premium requests needing either a premium popularity sort or a positive bookmark range
     *    (`[bookmarkMin] > 0 || [bookmarkMax] > 0`) borrow when [borrowingEnabled] is `true`:
     *    - Popularity sorts fall back to [BorrowFallbackTarget.POPULAR_PREVIEW].
     *    - Bookmark-range-only date sorts fall back to [BorrowFallbackTarget.PLAIN_SEARCH] so date
     *      ordering is never silently replaced with popularity preview.
     * 5. All other requests execute via [SearchRouteDecision.PlainSearch].
     */
    @JvmStatic
    @JvmOverloads
    public fun decide(
        isPremium: Boolean,
        sortType: String?,
        bookmarkMin: Int? = null,
        bookmarkMax: Int? = null,
        borrowingEnabled: Boolean = true,
    ): SearchRouteDecision {
        if (sortType == PixivSearchSorts.POPULAR_PREVIEW) {
            return SearchRouteDecision.PopularPreview(PopularPreviewReason.SELECTED_PREVIEW)
        }
        if (isPremium) {
            return SearchRouteDecision.PlainSearch
        }
        val wantsPremiumSort = PixivSearchSorts.isPopularSort(sortType)
        val wantsBookmarkFilter = (bookmarkMin ?: 0) > 0 || (bookmarkMax ?: 0) > 0
        if (wantsPremiumSort && !borrowingEnabled) {
            return SearchRouteDecision.PopularPreview(PopularPreviewReason.REMOTE_DISABLED)
        }
        if (borrowingEnabled && (wantsPremiumSort || wantsBookmarkFilter)) {
            val fallbackTarget = if (wantsPremiumSort) {
                BorrowFallbackTarget.POPULAR_PREVIEW
            } else {
                BorrowFallbackTarget.PLAIN_SEARCH
            }
            return SearchRouteDecision.BorrowedOfficial(fallbackTarget)
        }
        return SearchRouteDecision.PlainSearch
    }
}
