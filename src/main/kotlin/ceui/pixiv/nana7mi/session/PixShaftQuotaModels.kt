package ceui.pixiv.nana7mi.session

import java.io.IOException
import java.util.Collections
import java.util.Objects

/** Plan summary returned by PixShaft's borrow metering endpoints. */
public class PixShaftPlanInfo(
    public val key: String,
    public val label: String,
    public val multiplier: Int,
    public val expiresAtMs: Long?,
    public val source: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixShaftPlanInfo) return false
        return key == other.key &&
            label == other.label &&
            multiplier == other.multiplier &&
            expiresAtMs == other.expiresAtMs &&
            source == other.source
    }

    override fun hashCode(): Int = Objects.hash(key, label, multiplier, expiresAtMs, source)

    override fun toString(): String =
        "PixShaftPlanInfo(key=$key, label=$label, multiplier=$multiplier, expiresAtMs=$expiresAtMs, source=$source)"
}

/** One rolling quota bucket returned by `POST /v1/account/nana7mi/quota`. */
public class PixShaftQuotaBucket(
    public val key: String,
    public val scope: String,
    public val windowHours: Int,
    public val used: Double,
    public val max: Int,
    public val remaining: Double?,
    public val resetsAtMs: Long?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixShaftQuotaBucket) return false
        return key == other.key &&
            scope == other.scope &&
            windowHours == other.windowHours &&
            used == other.used &&
            max == other.max &&
            remaining == other.remaining &&
            resetsAtMs == other.resetsAtMs
    }

    override fun hashCode(): Int = Objects.hash(key, scope, windowHours, used, max, remaining, resetsAtMs)

    override fun toString(): String =
        "PixShaftQuotaBucket(key=$key, scope=$scope, windowHours=$windowHours, used=$used, max=$max, remaining=$remaining, resetsAtMs=$resetsAtMs)"
}

/** Read-only quota snapshot returned by [PixShaftBorrowClient.queryQuota]. */
public class PixShaftQuotaSnapshot(
    public val uid: Long,
    public val serverTimeMs: Long,
    public val plan: PixShaftPlanInfo?,
    quotas: List<PixShaftQuotaBucket>,
) {
    public val quotas: List<PixShaftQuotaBucket> = Collections.unmodifiableList(ArrayList(quotas))

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixShaftQuotaSnapshot) return false
        return uid == other.uid &&
            serverTimeMs == other.serverTimeMs &&
            plan == other.plan &&
            quotas == other.quotas
    }

    override fun hashCode(): Int = Objects.hash(uid, serverTimeMs, plan, quotas)

    override fun toString(): String =
        "PixShaftQuotaSnapshot(uid=$uid, serverTimeMs=$serverTimeMs, plan=$plan, quotas=$quotas)"
}

/** Outcome of [PixShaftBorrowClient.queryQuota]. */
public sealed interface PixShaftQuotaResult {
    public class Success(public val snapshot: PixShaftQuotaSnapshot) : PixShaftQuotaResult {
        override fun equals(other: Any?): Boolean = other is Success && snapshot == other.snapshot
        override fun hashCode(): Int = snapshot.hashCode()
        override fun toString(): String = "PixShaftQuotaResult.Success(snapshot=$snapshot)"
    }

    public class HttpFailure(public val statusCode: Int) : PixShaftQuotaResult {
        override fun equals(other: Any?): Boolean = other is HttpFailure && statusCode == other.statusCode
        override fun hashCode(): Int = statusCode
        override fun toString(): String = "PixShaftQuotaResult.HttpFailure(statusCode=$statusCode)"
    }

    public class NetworkFailure(public val cause: IOException) : PixShaftQuotaResult {
        override fun equals(other: Any?): Boolean = other is NetworkFailure && cause == other.cause
        override fun hashCode(): Int = cause.hashCode()
        override fun toString(): String = "PixShaftQuotaResult.NetworkFailure(cause=${cause.javaClass.simpleName})"
    }

    public class InvalidResponse(public val cause: Throwable? = null) : PixShaftQuotaResult {
        override fun equals(other: Any?): Boolean = other is InvalidResponse && cause == other.cause
        override fun hashCode(): Int = Objects.hashCode(cause)
        override fun toString(): String = "PixShaftQuotaResult.InvalidResponse(cause=${cause?.javaClass?.simpleName})"
    }
}
