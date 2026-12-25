package ceui.pixiv.nana7mi.session

import ceui.pixiv.nana7mi.session.internal.CryptoCompat
import ceui.pixiv.nana7mi.session.internal.MinimalJson
import java.io.File
import java.security.SecureRandom
import java.util.Objects

/**
 * Persisted scoped partner borrow session tokens (`ps_borrow_at_*` / `ps_borrow_rt_*`).
 *
 * [toString] redacts both tokens so session secrets cannot leak into logs.
 */
public class PixShaftStoredSession(
    public val uid: Long,
    public val accessToken: String,
    public val accessExpiresAtMs: Long,
    public val refreshToken: String,
    public val refreshExpiresAtMs: Long,
    public val app: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixShaftStoredSession) return false
        return uid == other.uid &&
            accessToken == other.accessToken &&
            accessExpiresAtMs == other.accessExpiresAtMs &&
            refreshToken == other.refreshToken &&
            refreshExpiresAtMs == other.refreshExpiresAtMs &&
            app == other.app
    }

    override fun hashCode(): Int = Objects.hash(
        uid,
        accessToken,
        accessExpiresAtMs,
        refreshToken,
        refreshExpiresAtMs,
        app,
    )

    override fun toString(): String =
        "PixShaftStoredSession(uid=$uid, accessToken=<redacted>, accessExpiresAtMs=$accessExpiresAtMs, " +
            "refreshToken=<redacted>, refreshExpiresAtMs=$refreshExpiresAtMs, app=$app)"
}

/**
 * Persistence contract for [PixShaftBorrowClient]:
 * - stable installation `device_id`
 * - active scoped borrow Bearer/refresh tokens
 * - durable outbox for rotated account payloads (`/v1/account/online`) and SHA-256 hashes of
 *   revoked refresh tokens (`/v1/account/nana7mi/invalid`)
 */
public interface PixShaftSessionStore {
    public fun loadOrCreateDeviceId(): String

    public fun loadSession(): PixShaftStoredSession?

    public fun saveSession(session: PixShaftStoredSession)

    public fun clearSession()

    public fun loadPendingOnlineReports(): Map<Long, PixShaftAccountPayload>

    public fun savePendingOnlineReport(uid: Long, payload: PixShaftAccountPayload): Boolean

    public fun removePendingOnlineReport(uid: Long)

    public fun loadPendingInvalidReports(): Map<Long, String>

    public fun savePendingInvalidReport(uid: Long, refreshTokenHash: String): Boolean

    public fun removePendingInvalidReport(uid: Long)

    /** Loads any persisted borrow telemetry event maps awaiting delivery. */
    public fun loadPendingTelemetryEvents(): List<Map<String, Any?>> = emptyList()

    /** Atomically replaces the persisted borrow telemetry outbox with [events]. */
    public fun savePendingTelemetryEvents(events: List<Map<String, Any?>>): Boolean = true

    public companion object {
        /** Thread-safe in-memory store suitable for tests or ephemeral JVM processes. */
        @JvmStatic
        public fun inMemory(): PixShaftSessionStore = InMemoryPixShaftSessionStore()

        /**
         * Pure-JVM `java.io.File`-backed durable store with atomic temp-file replacement and
         * owner-only file permissions. Works on JVM 11+ and Android API 21+ (for example
         * `File(context.noBackupFilesDir, "pixshaft-borrow")`).
         */
        @JvmStatic
        public fun fileBacked(directory: File): PixShaftSessionStore =
            FileBackedPixShaftSessionStore(directory)

        internal fun generateDeviceId(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return CryptoCompat.encodeBase64UrlNoPadding(bytes)
        }
    }
}

private class InMemoryPixShaftSessionStore : PixShaftSessionStore {
    private val lock = Any()
    private var deviceId: String? = null
    private var session: PixShaftStoredSession? = null
    private val onlineReports = LinkedHashMap<Long, PixShaftAccountPayload>()
    private val invalidReports = LinkedHashMap<Long, String>()
    private var telemetryEvents: List<Map<String, Any?>> = emptyList()

    override fun loadOrCreateDeviceId(): String = synchronized(lock) {
        deviceId ?: PixShaftSessionStore.generateDeviceId().also { deviceId = it }
    }

    override fun loadSession(): PixShaftStoredSession? = synchronized(lock) { session }

    override fun saveSession(session: PixShaftStoredSession) {
        synchronized(lock) { this.session = session }
    }

    override fun clearSession() {
        synchronized(lock) { this.session = null }
    }

    override fun loadPendingOnlineReports(): Map<Long, PixShaftAccountPayload> = synchronized(lock) {
        LinkedHashMap(onlineReports)
    }

    override fun savePendingOnlineReport(uid: Long, payload: PixShaftAccountPayload): Boolean {
        if (uid <= 0L) return false
        synchronized(lock) {
            onlineReports[uid] = payload
            invalidReports.remove(uid)
        }
        return true
    }

    override fun removePendingOnlineReport(uid: Long) {
        synchronized(lock) { onlineReports.remove(uid) }
    }

    override fun loadPendingInvalidReports(): Map<Long, String> = synchronized(lock) {
        LinkedHashMap(invalidReports)
    }

    override fun savePendingInvalidReport(uid: Long, refreshTokenHash: String): Boolean {
        if (uid <= 0L || refreshTokenHash.isBlank()) return false
        synchronized(lock) {
            invalidReports[uid] = refreshTokenHash
        }
        return true
    }

    override fun removePendingInvalidReport(uid: Long) {
        synchronized(lock) { invalidReports.remove(uid) }
    }

    override fun loadPendingTelemetryEvents(): List<Map<String, Any?>> = synchronized(lock) {
        telemetryEvents.map { LinkedHashMap(it) }
    }

    override fun savePendingTelemetryEvents(events: List<Map<String, Any?>>): Boolean {
        synchronized(lock) {
            telemetryEvents = events.map { LinkedHashMap(it) }
        }
        return true
    }
}

private class FileBackedPixShaftSessionStore(
    private val directory: File,
) : PixShaftSessionStore {

    private val lock = Any()
    private val deviceFile = File(directory, "device_id.txt")
    private val sessionFile = File(directory, "session.json")
    private val outboxFile = File(directory, "outbox.json")
    private val telemetryOutboxFile = File(directory, "telemetry_outbox.json")

    private var cachedDeviceId: String? = null
    private var sessionLoaded = false
    private var cachedSession: PixShaftStoredSession? = null
    private var outboxLoaded = false
    private val onlineReports = LinkedHashMap<Long, PixShaftAccountPayload>()
    private val invalidReports = LinkedHashMap<Long, String>()
    private var telemetryLoaded = false
    private var cachedTelemetryEvents: List<Map<String, Any?>> = emptyList()

    override fun loadOrCreateDeviceId(): String = synchronized(lock) {
        cachedDeviceId?.let { return it }
        val existing = readTextOrNull(deviceFile)?.trim()
        val resolved = if (existing != null && DEVICE_ID_REGEX.matches(existing)) {
            existing
        } else {
            val fresh = PixShaftSessionStore.generateDeviceId()
            writeAtomic(deviceFile, fresh)
            fresh
        }
        cachedDeviceId = resolved
        resolved
    }

    override fun loadSession(): PixShaftStoredSession? = synchronized(lock) {
        if (!sessionLoaded) {
            cachedSession = readSessionFromDisk()
            sessionLoaded = true
        }
        cachedSession
    }

    override fun saveSession(session: PixShaftStoredSession) {
        synchronized(lock) {
            cachedSession = session
            sessionLoaded = true
            val obj = LinkedHashMap<String, Any?>()
            obj["uid"] = session.uid
            obj["access_token"] = session.accessToken
            obj["access_expires_at"] = session.accessExpiresAtMs
            obj["refresh_token"] = session.refreshToken
            obj["refresh_expires_at"] = session.refreshExpiresAtMs
            if (session.app != null) obj["app"] = session.app
            writeAtomic(sessionFile, MinimalJson.encode(obj))
        }
    }

    override fun clearSession() {
        synchronized(lock) {
            cachedSession = null
            sessionLoaded = true
            runCatching { if (sessionFile.exists()) sessionFile.delete() }
        }
    }

    override fun loadPendingOnlineReports(): Map<Long, PixShaftAccountPayload> = synchronized(lock) {
        ensureOutboxLoaded()
        LinkedHashMap(onlineReports)
    }

    override fun savePendingOnlineReport(uid: Long, payload: PixShaftAccountPayload): Boolean {
        if (uid <= 0L) return false
        return synchronized(lock) {
            ensureOutboxLoaded()
            onlineReports[uid] = payload
            invalidReports.remove(uid)
            persistOutboxLocked()
        }
    }

    override fun removePendingOnlineReport(uid: Long) {
        synchronized(lock) {
            ensureOutboxLoaded()
            if (onlineReports.remove(uid) != null) {
                persistOutboxLocked()
            }
        }
    }

    override fun loadPendingInvalidReports(): Map<Long, String> = synchronized(lock) {
        ensureOutboxLoaded()
        LinkedHashMap(invalidReports)
    }

    override fun savePendingInvalidReport(uid: Long, refreshTokenHash: String): Boolean {
        if (uid <= 0L || refreshTokenHash.isBlank()) return false
        return synchronized(lock) {
            ensureOutboxLoaded()
            invalidReports[uid] = refreshTokenHash
            persistOutboxLocked()
        }
    }

    override fun removePendingInvalidReport(uid: Long) {
        synchronized(lock) {
            ensureOutboxLoaded()
            if (invalidReports.remove(uid) != null) {
                persistOutboxLocked()
            }
        }
    }

    override fun loadPendingTelemetryEvents(): List<Map<String, Any?>> = synchronized(lock) {
        ensureTelemetryLoaded()
        cachedTelemetryEvents.map { LinkedHashMap(it) }
    }

    override fun savePendingTelemetryEvents(events: List<Map<String, Any?>>): Boolean = synchronized(lock) {
        telemetryLoaded = true
        val copy = events.map { LinkedHashMap(it) }
        cachedTelemetryEvents = copy
        if (copy.isEmpty()) {
            runCatching { if (telemetryOutboxFile.exists()) telemetryOutboxFile.delete() }.isSuccess
        } else {
            val root = LinkedHashMap<String, Any?>()
            root["events"] = copy
            writeAtomic(telemetryOutboxFile, MinimalJson.encode(root))
        }
    }

    private fun ensureTelemetryLoaded() {
        if (telemetryLoaded) return
        telemetryLoaded = true
        val raw = readTextOrNull(telemetryOutboxFile) ?: return
        try {
            val root = MinimalJson.parseObject(raw)
            val list = MinimalJson.asList(root["events"]) ?: return
            val restored = ArrayList<Map<String, Any?>>(list.size)
            for (item in list) {
                val obj = MinimalJson.asObject(item) ?: continue
                restored.add(LinkedHashMap(obj))
            }
            cachedTelemetryEvents = restored
        } catch (_: Exception) {
            // Corrupt telemetry outbox is isolated safely rather than crashing startup.
        }
    }

    private fun readSessionFromDisk(): PixShaftStoredSession? {
        val raw = readTextOrNull(sessionFile) ?: return null
        return try {
            val obj = MinimalJson.parseObject(raw)
            val uid = MinimalJson.asLong(obj["uid"])?.takeIf { it > 0L } ?: return null
            val accessToken = MinimalJson.asString(obj["access_token"])?.takeIf { it.isNotBlank() } ?: return null
            val accessExpiresAt = MinimalJson.asLong(obj["access_expires_at"]) ?: return null
            val refreshToken = MinimalJson.asString(obj["refresh_token"])?.takeIf { it.isNotBlank() } ?: return null
            val refreshExpiresAt = MinimalJson.asLong(obj["refresh_expires_at"]) ?: return null
            val app = MinimalJson.asString(obj["app"])
            PixShaftStoredSession(
                uid = uid,
                accessToken = accessToken,
                accessExpiresAtMs = accessExpiresAt,
                refreshToken = refreshToken,
                refreshExpiresAtMs = refreshExpiresAt,
                app = app,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureOutboxLoaded() {
        if (outboxLoaded) return
        outboxLoaded = true
        val raw = readTextOrNull(outboxFile) ?: return
        try {
            val root = MinimalJson.parseObject(raw)
            val onlineMap = MinimalJson.asObject(root["online"])
            if (onlineMap != null) {
                for ((k, v) in onlineMap) {
                    val uid = k.toLongOrNull()?.takeIf { it > 0L } ?: continue
                    val payloadObj = MinimalJson.asObject(v) ?: continue
                    val payload = PixShaftAccountPayload.fromWireMap(payloadObj, fallbackUid = uid) ?: continue
                    onlineReports[uid] = payload
                }
            }
            val invalidMap = MinimalJson.asObject(root["invalid"])
            if (invalidMap != null) {
                for ((k, v) in invalidMap) {
                    val uid = k.toLongOrNull()?.takeIf { it > 0L } ?: continue
                    val hash = MinimalJson.asString(v)?.takeIf { HEX64_REGEX.matches(it) } ?: continue
                    invalidReports[uid] = hash
                }
            }
        } catch (_: Exception) {
            // Corrupt outbox is isolated safely rather than crashing startup.
        }
    }

    private fun persistOutboxLocked(): Boolean {
        val online = LinkedHashMap<String, Any?>()
        for ((uid, payload) in onlineReports) {
            online[uid.toString()] = payload.toWireMap()
        }
        val invalid = LinkedHashMap<String, Any?>()
        for ((uid, hash) in invalidReports) {
            invalid[uid.toString()] = hash
        }
        val root = LinkedHashMap<String, Any?>()
        root["online"] = online
        root["invalid"] = invalid
        return writeAtomic(outboxFile, MinimalJson.encode(root))
    }

    private fun readTextOrNull(file: File): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (_: Exception) {
        null
    }

    private fun writeAtomic(target: File, content: String): Boolean {
        return try {
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                return false
            }
            val temp = File(directory, "${target.name}.tmp.${System.nanoTime()}")
            temp.writeText(content, Charsets.UTF_8)
            restrictOwnerPermissions(temp)
            if (!temp.renameTo(target)) {
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.delete()
                    return false
                }
            }
            restrictOwnerPermissions(target)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun restrictOwnerPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }

    private companion object {
        val DEVICE_ID_REGEX: Regex = Regex("^[A-Za-z0-9_-]{16,128}$")
        val HEX64_REGEX: Regex = Regex("^[0-9a-fA-F]{64}$")
    }
}
