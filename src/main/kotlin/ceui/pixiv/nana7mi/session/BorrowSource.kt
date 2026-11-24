package ceui.pixiv.nana7mi.session

import java.util.Locale
import java.util.Objects

/**
 * Identifies the originating platform/build and owning application of a borrowed-account request.
 *
 * Every [Nana7miSessionEngine] must declare a [BorrowSource] so dispatchers, cache-metering ports,
 * observers, and backends can attribute traffic both at exact build/variant granularity ([id], e.g.
 * `shaft-github-release`, `shaft-github-debug`, `shaft-google-release`, `shaft-google-debug`,
 * `pixez`, `pixiv-viewer-app`) and at parent application level ([app], e.g. `shaft`, `pixez`,
 * `pixiv-viewer-app`).
 *
 * Implemented as a non-`data` immutable class with [Builder] / [newBuilder] to preserve binary
 * compatibility across future SDK releases.
 */
public class BorrowSource private constructor(
    /** Exact normalized platform/variant identifier (lowercase slug, 1..64 chars). */
    public val id: String,
    /** Owning application / family identifier (lowercase slug, 1..64 chars). */
    public val app: String,
) {
    /** Returns `true` if this source belongs to [app] (case-insensitive, trimmed). */
    public fun isApp(app: String): Boolean = this.app == normalizeSlug(app, "app")

    /** Creates a mutable [Builder] initialized with all fields of this source. */
    public fun newBuilder(): Builder = Builder()
        .id(id)
        .app(app)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BorrowSource) return false
        return id == other.id && app == other.app
    }

    override fun hashCode(): Int = Objects.hash(id, app)

    override fun toString(): String = "BorrowSource(id=$id, app=$app)"

    @Nana7miDsl
    public class Builder {
        public var id: String = ""
        public var app: String? = null

        public fun id(id: String): Builder = apply { this.id = id }
        public fun app(app: String?): Builder = apply { this.app = app }

        public fun build(): BorrowSource {
            val normalizedId = normalizeSlug(id, "borrowSource id")
            val derivedApp = deriveApp(normalizedId)
            val normalizedApp = app?.let { normalizeSlug(it, "borrowSource app") } ?: derivedApp
            if (isShaftId(normalizedId)) {
                require(normalizedApp == APP_SHAFT) {
                    "borrowSource '$normalizedId' belongs to app '$APP_SHAFT', got '$normalizedApp'"
                }
            }
            return BorrowSource(id = normalizedId, app = normalizedApp)
        }
    }

    public companion object {
        /** Maximum length of [id] and [app] wire slugs. */
        public const val MAX_LENGTH: Int = 64

        /** Canonical application identifier shared by all Pixiv-Shaft variants. */
        public const val APP_SHAFT: String = "shaft"

        /** Recommended HTTP header carrying [BorrowSource.id]. */
        public const val HEADER_SOURCE: String = "X-Borrow-Source"

        /** Recommended HTTP header carrying [BorrowSource.app]. */
        public const val HEADER_APP: String = "X-Borrow-App"

        private val SLUG_REGEX: Regex = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        @JvmField
        public val SHAFT_GITHUB_DEBUG: BorrowSource = shaft("github", "debug")

        @JvmField
        public val SHAFT_GITHUB_RELEASE: BorrowSource = shaft("github", "release")

        @JvmField
        public val SHAFT_GOOGLE_DEBUG: BorrowSource = shaft("google", "debug")

        @JvmField
        public val SHAFT_GOOGLE_RELEASE: BorrowSource = shaft("google", "release")

        /**
         * Derives the owning [app] slug from [sourceId].
         *
         * All `shaft` / `shaft-*` identifiers map to `shaft`. Other identifiers (including
         * hyphenated app names such as `pixiv-viewer-app`) keep their full normalized slug unless
         * an explicit [app] is supplied via [of] or [variant].
         */
        @JvmStatic
        public fun deriveApp(sourceId: String): String {
            val normalized = normalizeSlug(sourceId, "borrowSource id")
            return if (isShaftId(normalized)) APP_SHAFT else normalized
        }

        /**
         * Builds a [BorrowSource] from [id] and an optional [app] (derived via [deriveApp] when null).
         */
        @JvmStatic
        @JvmOverloads
        public fun of(id: String, app: String? = null): BorrowSource =
            Builder().id(id).app(app).build()

        /**
         * Builds a variant source whose [id] joins [app] and [qualifiers] with `-` and whose
         * owning application is [app] (e.g. `variant("shaft", "github", "release")`).
         */
        @JvmStatic
        public fun variant(app: String, vararg qualifiers: String): BorrowSource {
            val normalizedApp = normalizeSlug(app, "borrowSource app")
            val parts = buildList(qualifiers.size + 1) {
                add(normalizedApp)
                for (qualifier in qualifiers) {
                    add(normalizeSlug(qualifier, "borrowSource qualifier"))
                }
            }
            return of(id = parts.joinToString("-"), app = normalizedApp)
        }

        /** Builds a Pixiv-Shaft source (`shaft-<channel>-<buildType>`, `app = "shaft"`). */
        @JvmStatic
        public fun shaft(channel: String, buildType: String): BorrowSource =
            variant(APP_SHAFT, channel, buildType)

        @JvmStatic
        public fun builder(): Builder = Builder()

        public inline fun create(block: Builder.() -> Unit): BorrowSource =
            Builder().apply(block).build()

        private fun isShaftId(normalizedId: String): Boolean =
            normalizedId == APP_SHAFT || normalizedId.startsWith("$APP_SHAFT-")

        private fun normalizeSlug(raw: String, label: String): String {
            val normalized = raw.trim().lowercase(Locale.ROOT)
            require(normalized.isNotEmpty()) { "$label must not be blank" }
            require(normalized.length <= MAX_LENGTH) {
                "$label must be at most $MAX_LENGTH characters"
            }
            require(SLUG_REGEX.matches(normalized)) {
                "$label '$raw' must match ${SLUG_REGEX.pattern}"
            }
            return normalized
        }
    }
}
