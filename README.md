# pixiv-premium-session

[![](https://jitpack.io/v/SoxiaLiSA/pixiv-premium-session.svg)](https://jitpack.io/#SoxiaLiSA/pixiv-premium-session)

纯 JVM Kotlin 借号会话管理库，从 [Pixiv-Shaft](https://github.com/CeuiLiSA/Pixiv-Shaft) 生产环境抽离，用于管理「借用第三方高权限账号完成检索与翻页」过程中的核心状态与并发问题：

- 强制借号来源归属（`BorrowSource`：区分精确渠道/构建标识 `id` 与归属应用 `app`，透传派发、缓存查询与观测事件）
- 最小权限凭据视图（`BorrowedAccess`：业务请求回调只拿到 `uid` / `accessToken` / `authorizationHeader()` / `expiresAtMs`，接触不到 `refreshToken` 或宿主 `payload` / 号主 PII）
- 跨客户端共享搜索缓存协议（`SearchCacheProtocol` 规范 SHA-256 Key、TTL 分档与防凭据泄露的 `isSafePixivNextUrl` 校验 + 每页操作级不可变回填凭证 `SearchCacheFillReceipt` / `SearchCacheFillReceiptStore` + `CacheLookupRequest` / `CacheStoreRequest` 自动透传 `requesterUid`、`requestId`、`bypassCache` 与有界重试）
- 账号派发、缓存游标延迟借号（含 HTTP 409 重放窗口过期换新 `requestId`）
- 借号搜索路由与回退决策（`PixivSearchRouting` / `PixivSearchSorts`：非会员人气排序 vs 收藏数区间筛选的借号与回退分流）
- Pixiv OAuth 400 过期匹配器（`PixivOAuthFailureMatcher`：零 HTTP 客户端依赖、惰性读取错误体）
- 主动续期（服务端标记过期 / 本地过期窗口到期）与被动续期（上游返回 token 失效后刷新并重试一次）
- OAuth 刷新轮转后的 `NonCancellable` 持久化前置校验（落盘失败则拒绝继续，避免刷新后新 token 丢失）
- 进程级 FIFO 串行租约（外层协程取消时仍等待在途阻塞刷新与落盘退出后再释放信号量）
- 有界时间预算的传输层重试（仅重试幂等请求，不重放 `requestId == null` 与 TLS 失败）
- 会员状态归属校验（避免 OAuth 响应缺省 `is_premium` 时把付费账号误降级）

模块基于 `java-library` + `org.jetbrains.kotlin.jvm`（编译输出 **JVM 11 字节码**，开启 `explicitApi()`），**不依赖 Android SDK、OkHttp、Retrofit、Gson、MMKV、Timber 或 Hilt**。生成的 POM 运行时依赖仅包含 `kotlinx-coroutines-core-jvm` 与 `kotlin-stdlib`，内置 `META-INF/proguard/pixiv-premium-session.pro`（无反射、无序列化框架，无需额外 keep 规则）。

---

## 1. 引入方式

### settings.gradle.kts

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

### build.gradle.kts

```kotlin
dependencies {
    implementation("com.github.SoxiaLiSA:pixiv-premium-session:3.1.1")
}
```

> 包名：`ceui.pixiv.nana7mi.session`。  
> 最低要求：JVM 11+ / Android `minSdk 21+`（需 Kotlin Coroutines 环境；使用 `LocalDate` 需 API 26+ 或 `coreLibraryDesugaring`）。  
> `3.1.1` 对 `3.0.0` / `3.1.0` 完全源码与二进制兼容（开启 `-Xjvm-default=all-compatibility` 生成真 JVM `default` 接口方法并保留 `DefaultImpls` 桥接）；从 `2.0.0` 升级的用户请参见 [第 8 节：版本演进与迁移](#8-版本演进与迁移)。

---

## 2. 核心概念与生命周期

接入前只需要明确两个作用域：

1. **`Nana7miSessionEngine<A>`（进程级 / 单例）**
   - 构造过程不做任何 I/O，不启线程、不启协程，可直接放在 DI `@Singleton` 中。
   - 内部持有一个进程级 `SerialExecutionCoordinator`（默认 FIFO `Semaphore(1)`，也可在构造时注入自定义实例）和一个 `NetworkRetryExecutor`，供它创建的所有会话共享；暴露 `borrowSource`、`isClosed`、`config`、`serialCoordinator`、`retryExecutor`。
   - 实现 `AutoCloseable`：调用 `close()` 后，`isClosed` 变为 `true`，再调 `newSession()` 会抛出 `SessionEngineClosedException`，存量会话的新借号请求会直接返回 `AcquireResult.Closed`；已在途的 `NonCancellable` 落盘会自然完成。**进程级引擎不要在单次搜索结束后关闭。**
2. **`BorrowedSession<A>`（单次搜索 / 单套翻页游标级别）**
   - 每次发起新的首屏请求时，必须通过 `engine.newSession()` 创建新实例；自动继承引擎的 `borrowSource`。
   - 原因：如果上一轮搜索被取消得较晚，旧协程的延迟回写只会作用在旧 `BorrowedSession` 上，不会污染新一轮搜索的 `next_url` 翻页上下文。

---

## 3. 配置项一览

`Nana7miSessionConfig` 包含 **必填 5 项 + 可选 9 项**；通过 `Nana7miSessionEngine.create<A> { ... }` / `Nana7miSessionEngine.builder<A>()` 构建引擎时，还可额外配置可选的 `serialCoordinator`：

| 字段 | 所属配置 | 是否必填 | 默认值 | 说明 |
|---|---|---|---|---|
| `borrowSource` | `Config` / `Engine` | **必填** | 无 | `BorrowSource`：声明借号发起方来源（精确标识 `id` 与归属应用 `app`），也支持 Builder 便捷方法 `borrowSource(id)` / `borrowSource(id, app)`；自动透传至 `AccountDispatcher`、`BorrowedPageCache` 与观测事件 |
| `dispatcher` | `Config` / `Engine` | **必填** | 无 | `AccountDispatcher<A>`：接收 `DispatchRequest(requesterUid, requestId, source)` 向后端借号，必须把 HTTP/网络/解析异常映射为 `AcquireResult<A>` |
| `tokenRefresher` | `Config` / `Engine` | **必填** | 无 | `AccountTokenRefresher`：用借来账号的 `refreshToken` 独立刷新，**严禁修改宿主当前登录态** |
| `payloadUpdater` | `Config` / `Engine` | **必填** | 无 | `AccountPayloadUpdater<A>`：把刷新后的新 token 与会员判定合并回宿主账号对象 `A` |
| `reportStore` | `Config` / `Engine` | **必填** | 无 | `AccountReportStore<A>`：持久化刷新后的新账号或吊销的 refresh token，并尝试上报后端 |
| `authFailureClassifier` | `Config` / `Engine` | 可选 | `AuthFailureClassifier.NEVER` | 识别上游接口「access token 过期」错误。**不配置则不会触发请求失败后的被动刷新重试** |
| `accessPolicy` | `Config` / `Engine` | 可选 | `SessionAccessPolicy.ALWAYS_ALLOWED` | 借号前门禁（例如渠道隔离：返回 `AccessDecision.Denied(reason)` 直接短路，不发任何网络请求；也提供工厂 `SessionAccessPolicy.denied(reason)`） |
| `retryPolicy` | `Config` / `Engine` | 可选 | `NetworkRetryPolicy.DEFAULT` | 默认总预算 `15_000ms`、重试延迟 `250ms`、最小剩余窗口 `1_000ms`、`maxRetries = 1`（另有 `NetworkRetryPolicy.NONE` 关闭重试） |
| `transportFailureClassifier` | `Config` / `Engine` | 可选 | `TransportFailureClassifier.DEFAULT` | 识别可重试传输错误（超时/DNS/建连/Socket/Cronet/IO）；TLS 与取消默认不重试 |
| `requestIdGenerator` | `Config` / `Engine` | 可选 | `RequestIdGenerator.UUID` | 生成贯穿缓存查询、借号派发与埋点的幂等 `requestId` |
| `clock` | `Config` / `Engine` | 可选 | `SessionClock.SYSTEM` | 墙钟（token 过期判定）+ 单调时钟（重试预算、串行等待耗时） |
| `observer` | `Config` / `Engine` | 可选 | `SessionObserver.NO_OP` | 仅含元数据的结构化事件回调，可用 `SessionObserver.composite(...)` 组合多个观察者 |
| `tokenValidDurationMs` | `Config` / `Engine` | 可选 | `55 * 60_000L`（55 分钟） | 本地刷新后重新计算的过期窗口，必须 `> 0` |
| `ioDispatcher` | `Config` / `Engine` | 可选 | `Dispatchers.IO` | `ExecutionLease.guarded` 执行借号与 OAuth 刷新的调度器 |
| `serialCoordinator` | 仅 `Engine` | 可选 | 引擎内置默认实现 | 注入自定义的 `SerialExecutionCoordinator`（例如跨引擎共享或单测替换） |

### 3.1 `BorrowSource` 借号来源规范

`BorrowSource` 用两个不可变规范化字段描述借号源头：

- `id`：精确的平台 / 渠道 / 构建变体标识（如 `shaft-github-release`、`shaft-google-debug`、`pixez`、`pixiv-viewer-app`）
- `app`：归属应用族标识（如 `shaft`、`pixez`、`pixiv-viewer-app`），可用 `source.isApp("shaft")` 判断归属

构造方式与规则：

- **内置 Shaft 常量**：`BorrowSource.SHAFT_GITHUB_DEBUG`、`BorrowSource.SHAFT_GITHUB_RELEASE`、`BorrowSource.SHAFT_GOOGLE_DEBUG`、`BorrowSource.SHAFT_GOOGLE_RELEASE`
- **工厂方法**：
  - `BorrowSource.shaft(channel, buildType)` → `id = "shaft-<channel>-<buildType>"`, `app = "shaft"`
  - `BorrowSource.variant(app, vararg qualifiers)` → 用 `-` 拼接生成 `id`，同时将 `app` 固定为指定应用名
  - `BorrowSource.of(id, app = null)` / `BorrowSource.create { ... }` / `BorrowSource.builder()` → 未显式传入 `app` 时通过 `BorrowSource.deriveApp(id)` 自动推导
- **规范化与校验**：自动 `trim()` 并转小写，必须满足 `^[a-z0-9][a-z0-9._-]{0,63}$`（最长 `BorrowSource.MAX_LENGTH = 64`）。所有 `shaft` 或 `shaft-*` 的 `id` 一律强制归属 `app = BorrowSource.APP_SHAFT`（`"shaft"`），显式传其他 `app` 会抛 `IllegalArgumentException`；其他带连字符的第三方标识（如 `pixiv-viewer-app`）默认保留完整 `id` 作为 `app`，除非显式指定 `app` 或使用 `variant(...)`。
- **推荐传输约定**：请求头常量 `BorrowSource.HEADER_SOURCE`（`X-Borrow-Source`）与 `BorrowSource.HEADER_APP`（`X-Borrow-App`），配合后端签名 JSON Body 的 `source` / `app` 字段使用。

---

## 4. 完整接入示例（Kotlin）

示例中的 `MyTokenPayload` 代表宿主自己的最小化令牌载荷（仅保存借号与刷新必需字段，不包含邮箱、用户名或头像等号主隐私资料）。

### 4.1 装配进程级引擎

```kotlin
import ceui.pixiv.nana7mi.session.AccessDecision
import ceui.pixiv.nana7mi.session.AccountDispatcher
import ceui.pixiv.nana7mi.session.AccountPayloadUpdater
import ceui.pixiv.nana7mi.session.AccountReportStore
import ceui.pixiv.nana7mi.session.AccountTokenRefresher
import ceui.pixiv.nana7mi.session.AcquireResult
import ceui.pixiv.nana7mi.session.AuthFailureClassifier
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedAccount
import ceui.pixiv.nana7mi.session.MembershipPolicy
import ceui.pixiv.nana7mi.session.Nana7miSessionEngine
import ceui.pixiv.nana7mi.session.PixivOAuthFailureMatcher
import ceui.pixiv.nana7mi.session.RateLimitInfo
import ceui.pixiv.nana7mi.session.RefreshedTokens
import ceui.pixiv.nana7mi.session.SessionAccessPolicy
import ceui.pixiv.nana7mi.session.SessionObserver
import ceui.pixiv.nana7mi.session.TokenRefreshOutcome
import java.io.IOException
import kotlinx.coroutines.CancellationException

// 推荐最小化令牌载荷：仅保留借号与刷新必需字段，不包含邮箱、用户名、昵称或头像等个人资料
data class MyTokenPayload(
    val uid: Long,
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Int,
    val isPremium: Boolean?,
)

fun createEngine(
    durableOutbox: AccountReportStore<MyTokenPayload>,
    isFeatureEnabled: () -> Boolean,
    loggerObserver: SessionObserver,
    quotaObserver: SessionObserver,
): Nana7miSessionEngine<MyTokenPayload> = Nana7miSessionEngine.create {

    // 0. 借号源头（必填）：Shaft 各变体统一归属 app="shaft"，第三方 App 填写自身标识（如 pixez / pixiv-viewer-app）
    borrowSource = BorrowSource.SHAFT_GITHUB_RELEASE // 或 BorrowSource.of("pixez") / BorrowSource.of("pixiv-viewer-app")

    // 1. 借号派发端口：将后端响应映射为 AcquireResult，不要吞掉 CancellationException
    dispatcher = AccountDispatcher { request ->
        if (request.requesterUid <= 0L) return@AccountDispatcher AcquireResult.InvalidRequest
        try {
            // 建议同时透传请求头 BorrowSource.HEADER_SOURCE / BorrowSource.HEADER_APP
            // 以及签名 Body 字段 source / app（服务端若不支持新 Body 字段可按能力协商降级仅发 Header）
            val resp = backendApi.dispatch(
                uid = request.requesterUid,
                requestId = request.requestId,
                source = request.source.id,
                app = request.source.app,
                headers = mapOf(
                    BorrowSource.HEADER_SOURCE to request.source.id,
                    BorrowSource.HEADER_APP to request.source.app,
                ),
            )
            when (resp.httpCode) {
                200 -> {
                    val dto = resp.account ?: return@AccountDispatcher AcquireResult.InvalidResponse()
                    if (dto.isPremium == false) {
                        return@AccountDispatcher AcquireResult.NotPremium(uid = dto.uid, payload = dto)
                    }
                    AcquireResult.Success(
                        BorrowedAccount.create(dto) {
                            uid = dto.uid
                            accessToken = dto.accessToken
                            refreshToken = dto.refreshToken
                            updatedAtMs = resp.updatedAtMs
                            expiresAtMs = resp.expiresAtMs
                            expired = resp.expired
                            isPremium = dto.isPremium
                        },
                    )
                }
                404 -> AcquireResult.NoAccount
                429 -> AcquireResult.RateLimited(
                    RateLimitInfo.create {
                        retryAfterSeconds = resp.retryAfterSeconds
                        scope = resp.scope
                        resetsAtMs = resp.resetsAtMs
                        serverTimeMs = resp.serverTimeMs
                    },
                )
                else -> AcquireResult.HttpFailure(resp.httpCode)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            AcquireResult.NetworkFailure(io)
        } catch (e: Exception) {
            AcquireResult.InvalidResponse(e)
        }
    }

    // 2. OAuth 刷新端口：仅刷新借来账号，不能改写宿主当前登录态
    tokenRefresher = AccountTokenRefresher { _, refreshToken ->
        try {
            val oauth = oauthClient.refreshWithoutTouchingLogin(refreshToken)
            TokenRefreshOutcome.Success(
                RefreshedTokens.create {
                    accessToken = oauth.accessToken
                    this.refreshToken = oauth.refreshToken
                    expiresInSeconds = oauth.expiresIn
                    reportedUid = oauth.userId          // 若响应不含 uid 传 null
                    reportedIsPremium = oauth.isPremium // 若响应不含会员标记传 null
                },
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: InvalidGrantException) {
            TokenRefreshOutcome.InvalidRefreshToken(e)
        } catch (e: Exception) {
            TokenRefreshOutcome.Failed(e)
        }
    }

    // 3. 载荷合并端口：attributedPremium 已经过 MembershipPolicy.attribute(reportedUid, uid, reportedIsPremium) 校验
    payloadUpdater = AccountPayloadUpdater { previous, tokens, attributedPremium ->
        previous.copy(
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken,
            expiresIn = tokens.expiresInSeconds,
            isPremium = MembershipPolicy.merge(previous.isPremium, attributedPremium),
        )
    }

    // 4. 持久化上报端口：生产环境必须使用磁盘持久化 Outbox（见第 6 节说明）
    reportStore = durableOutbox

    // 5. 被动刷新触发条件：直接使用 PixivOAuthFailureMatcher，仅在 HTTP 400 时懒读 errorBody
    authFailureClassifier = PixivOAuthFailureMatcher.classifier(
        httpStatus = { (it as? HttpException)?.code() },
        errorBody = { (it as HttpException).response()?.errorBody()?.string() },
    )

    // 6. 可选：构建渠道或运行时门禁
    accessPolicy = SessionAccessPolicy {
        if (isFeatureEnabled()) AccessDecision.Allowed
        else AccessDecision.Denied("disabled")
    }

    // 7. 可选：事件观测（每个 observer 异常相互隔离，不会打断主流程）
    observer = SessionObserver.composite(loggerObserver, quotaObserver)
}
```

### 4.2 缓存端口示例（`BorrowedPageCache` + `SearchCacheProtocol` + `SearchCacheFillReceiptStore`）

若接入服务端共享搜索缓存，使用 `SearchCacheProtocol` 生成跨客户端一致的 SHA-256 Key 与 TTL，并校验 `isSafePixivNextUrl` 防止借用凭据泄露；使用 `SearchCacheFillReceiptStore` 管理一次性回填凭证。`lookup` 收到带 `requesterUid` / `requestId` / `source` / `page` 的 `CacheLookupRequest`，且在 `requestId != null` 时由引擎自动复用 `retryExecutor` 重试瞬时传输错误：

```kotlin
import ceui.pixiv.nana7mi.session.BorrowedPageCache
import ceui.pixiv.nana7mi.session.CacheLookupRequest
import ceui.pixiv.nana7mi.session.CacheStoreRequest
import ceui.pixiv.nana7mi.session.SearchCacheFillReceiptStore
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchCacheProtocol

class RemoteSearchPageCache(
    private val kind: SearchCacheKind,
    private val cacheKey: String,
    private val maxAgeMs: Long,
    private val receipts: SearchCacheFillReceiptStore,
) : BorrowedPageCache<SearchPage> {
    override suspend fun lookup(request: CacheLookupRequest): SearchPage? {
        if (request.requesterUid <= 0L) return null
        receipts.invalidate(request.requesterUid, kind, cacheKey)
        val resp = cacheApi.lookup(
            uid = request.requesterUid,
            kind = kind.wire,
            key = cacheKey,
            maxAgeMs = maxAgeMs,
            page = request.page.wire,
            requestId = request.requestId,
            source = request.source.id,
            app = request.source.app,
        )
        val decoded = resp.decodeOrNull()?.takeIf { SearchCacheProtocol.isSafePixivNextUrl(it.nextUrl) }
        if (decoded == null && resp.hit == false && request.requestId != null) {
            receipts.record(request.requesterUid, kind, cacheKey, resp.storeToken)
        }
        return decoded
    }

    override fun store(request: CacheStoreRequest<SearchPage>) {
        val token = receipts.consume(request.requesterUid, kind, cacheKey) ?: return
        // 仅在真实借号请求成功后触发，绝不会写入 fallback / directRequest 的结果
        cacheApi.storeAsync(request.requesterUid, kind.wire, cacheKey, request.value, token)
    }
}
```

### 4.2.1 搜索借号路由决策（`PixivSearchRouting`）

在调用 `BorrowedSession.executeFirstPage` 之前，使用 `PixivSearchRouting.decide(...)` 统一决定首屏走普通直连、热度预览还是借号官方搜索（以及借号失败时的回退目标）：

```kotlin
when (val decision = PixivSearchRouting.decide(
    isPremium = viewerIsPremium,
    sortType = sortType,
    bookmarkMin = bookmarkMin,
    bookmarkMax = bookmarkMax,
    borrowingEnabled = remoteBorrowingEnabled,
)) {
    SearchRouteDecision.PlainSearch -> plainSearchRequest()
    is SearchRouteDecision.PopularPreview -> popularPreviewRequest(decision.reason.wire)
    is SearchRouteDecision.BorrowedOfficial -> session.executeFirstPage {
        // ...
        fallback {
            when (decision.fallbackTarget) {
                BorrowFallbackTarget.POPULAR_PREVIEW -> popularPreviewRequest(it.code)
                BorrowFallbackTarget.PLAIN_SEARCH -> plainSearchRequest()
            }
        }
        request { access -> officialSearchRequest(access.authorizationHeader()) }
    }
}
```

### 4.3 首屏与翻页编排

```kotlin
import ceui.pixiv.nana7mi.session.BorrowedPageCache
import ceui.pixiv.nana7mi.session.BorrowedSession
import ceui.pixiv.nana7mi.session.FirstPageHooks
import ceui.pixiv.nana7mi.session.NextPageHooks
import ceui.pixiv.nana7mi.session.PaginationEndReason
import ceui.pixiv.nana7mi.session.executeFirstPage
import ceui.pixiv.nana7mi.session.executeNextPage

class SearchRepository(
    private val engine: Nana7miSessionEngine<MyTokenPayload>,
) {
    @Volatile
    private var session: BorrowedSession<MyTokenPayload> = engine.newSession()

    suspend fun loadFirstPage(
        requesterUid: Long,
        query: String,
        pageCache: BorrowedPageCache<SearchPage>?,
        hooks: FirstPageHooks = FirstPageHooks.NONE,
    ): SearchPage {
        val currentSession = engine.newSession()
        session = currentSession

        return currentSession.executeFirstPage {
            this.requesterUid = requesterUid
            idempotencyEnabled = true
            serialStage = "illust_first"
            requestStage = "official_search"
            cache = pageCache
            this.hooks = hooks
            describeSuccess { page -> "count=${page.items.size} has_next=${page.nextUrl != null}" }
            postProcess { page -> enrichLocalBookmarkState(page) }

            // 仅在借号失败、被门禁拒绝、引擎已关闭，或首屏内借号续期失败时触发。
            // 注意：执行 fallback 时进程级串行锁已经释放，不会阻塞其他借号请求。
            fallback { reason ->
                upstreamApi.searchPreview(query, fallbackCode = reason.code)
            }

            // 业务请求回调仅拿到最小权限的 BorrowedAccess（只含 uid / accessToken / expiresAtMs），
            // 无法接触 refreshToken 或任何账号资料。
            request { access ->
                upstreamApi.searchOfficial(access.authorizationHeader(), query)
            }
        }
    }

    suspend fun loadNextPage(
        requesterUid: Long,
        nextUrl: String,
        pageCache: BorrowedPageCache<SearchPage>?,
        hooks: NextPageHooks = NextPageHooks.NONE,
    ): SearchPage = session.executeNextPage {
        this.requesterUid = requesterUid
        idempotencyEnabled = true
        serialStage = "illust_next"
        requestStage = "official_next"
        cache = pageCache
        this.hooks = hooks
        describeSuccess { page -> "count=${page.items.size} has_next=${page.nextUrl != null}" }
        postProcess { page -> enrichLocalBookmarkState(page) }

        // 当首屏走的是 fallback（会话仍停留在 Idle）时，翻页走调用方自己的会话
        directRequest {
            upstreamApi.nextPageWithOwnToken(nextUrl)
        }

        // 注意：endPagination 是非挂起回调 (PaginationEndReason) -> T。
        // 借号游标无法用非会员账号续翻，遇到 ALREADY_LOST 或 RENEWAL_FAILED 时直接返回空末页终止翻页。
        endPagination { _: PaginationEndReason ->
            SearchPage.emptyTerminal()
        }

        request { access ->
            upstreamApi.nextPageOfficial(access.authorizationHeader(), nextUrl)
        }
    }
}
```

---

## 5. 会话状态机与关键行为语义

`BorrowedSession<A>` 通过 `state` 与只读 `stateFlow: StateFlow<BorrowedSessionState<A>>` 暴露 4 种互斥状态：

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> CachedCursor: 首屏命中缓存（markCursorFromCache，原子 CAS）
    Idle --> Active: acquireReady 成功拿到可用借用账号
    Idle --> Idle: 首屏借号失败（回退到 fallback，保持 Idle）
    CachedCursor --> Active: 翻页缓存未命中 -> acquireForCachedCursor 成功
    CachedCursor --> Lost: 翻页延迟借号失败 -> endPagination(RENEWAL_FAILED)
    Active --> Active: 主动或被动 token 续期成功
    Active --> Lost: 续期失败 / 会员失效 / 再次 acquireReady 失败
    Lost --> [*]
```

关键运行时不变量：

1. **`Lost` 不可逆**：一旦进入 `Lost`，后续任何 `acquireReady` / `acquireForCachedCursor` / `executeWithRefresh` 都不会把状态改回 `Active` 或 `CachedCursor`；`executeNextPage` 会直接走 `endPagination(PaginationEndReason.ALREADY_LOST)`，绝不用调用方自己的非会员 token 去请求高权限游标。
2. **首屏前置门禁优先于缓存**：如果引擎已关闭、会话已 `Lost` 或 `accessPolicy` 拒绝，`executeFirstPage` 会直接走 `fallback`，**不会**触发 `cache.lookup` 或申请串行锁；翻页若处于 `CachedCursor` 且引擎已关闭或被 `accessPolicy` 拒绝，同样跳过缓存并结束翻页。
3. **缓存命中与延迟借号（409 协议）**：
   - 首屏命中 `cache` 时，框架调用 `markCursorFromCache(paidRequestId, idempotencyEnabled)` 进入 `CachedCursor`（不消耗串行锁、不借号）。
   - 翻页若缓存未命中，`executeNextPage` 在串行锁内调用 `acquireForCachedCursor`：先拿首屏已扣费的 `paidRequestId` 去借号（避免重复扣额度）；若后端返回 `AcquireResult.HttpFailure(409)`（重放窗口已过期），框架发出 `SessionEvent.PaidRequestIdRejected` 并用 `requestIdGenerator.nextId()` 自动重试一次。
   - 若 `idempotencyEnabled == true` 且 `paidRequestId` 为空或空白，`CachedCursor` 构造直接抛 `IllegalArgumentException`。
4. **哪些错误走 `fallback` / `endPagination`，哪些直接抛给调用方**：
   - 只有借号失败（`AcquireResult.Failure` / 返回过期且不可用）或 `BorrowedAccountUnavailableException`（续期失败、会员失效、缓存游标借号失败）会触发 `fallback`（首屏）或 `endPagination`（翻页）。
   - 上游业务接口本身的异常（例如上游 500、重试耗尽后的网络超时、响应解析错误）**不会被框架吞掉**，会原样抛给调用方处理。
   - `CancellationException` 与 JVM `Error` 在所有路径（含缓存、观察者、重试、报告存储）一律透传。
5. **串行锁防早释与防队头阻塞**：
   - `SerialExecutionCoordinator.run` 使用 FIFO `Semaphore(1)`，其内部 `ExecutionLease.guarded` 维护引用计数并在 `ioDispatcher` 上执行借号/刷新。即使外层协程被取消，信号量也要等阻塞式 OAuth 刷新与 `NonCancellable` 持久化真正退出后才会归还给下一个等待者。
   - 首屏决定走 `fallback`、或翻页发现处于 `Idle` 决定走 `directRequest` 时，都会先退出 `serialCoordinator.run` 释放信号量，再执行自有账号请求。
6. **缓存绕过、回写时序与故障隔离**：
   - `FirstPageRequest` / `NextPageRequest` 支持 `bypassCache = true`：当 `idempotencyEnabled == true` 时仍会调用 `cache.lookup`（透传 `bypassCache = true` 与 `requestId` 以便向服务端协商绕过回填凭证），但框架强制忽略任何返回值并直接借号现查，绝不进入 `CachedCursor`；当 `requestId == null` 时跳过 `cache.lookup`。
   - 真实借号请求完成后，框架严格按 **`aroundBorrowedRequest` 返回 → `cache.store(raw)` → `postProcess(raw)` → `hooks.onBorrowedPageResult(fromCache = false)`** 顺序执行：既保证 `cache.store` 拿到未经 `postProcess` 修改的原始响应，又保证 `aroundBorrowedRequest` 记录的成功遥测 / 核验上下文在 `cache.store` 调用时已同步就绪（无需跨协程等待）。
   - `BorrowedPageCache.lookup` / `store` 抛出的 `Exception` 会被捕获并上报 `SessionEvent.CacheOperationFailed`，按未命中 / 跳过回写降级，不会导致主请求失败；`store` 仅在真实借号请求成功后调用，绝不把 `fallback` 或 `directRequest` 的结果写入借号缓存。
   - `FirstPageHooks.onBorrowedPageResult(fromCache)` 与 `NextPageHooks.onBorrowedPageResult(fromCache)` 仅在借号链路成功产页时回调（缓存命中传 `true`，实时借号传 `false`），`fallback` / `directRequest` / `endPagination` 均不触发。
   - `SessionObserver.onEvent` 抛出的 `Exception` 被 `SafeSessionObserver` 与 `SessionObserver.composite` 隔离，不影响状态机与返回结果；所有借号派发与延迟借号事件（`FetchStarted`、`FetchCompleted`、`PaidRequestIdRejected`、`CachedCursorBorrowStarted`）均携带 `source: BorrowSource`。
7. **有界重试规则（`NetworkRetryExecutor`）**：
   - 预算按单调时钟从第 1 次尝试开始计算：`remainingMs = totalBudgetMs - elapsedMs - retryDelayMs`。若 `remainingMs <= 0` 或 `< minRetryWindowMs`，不再重试。
   - 重试尝试本身受 `withTimeoutOrNull(remainingMs)` 约束；若内部预算超时，会抛出/返回**第 1 次尝试的原始错误**，而外部协程取消则正常抛出 `CancellationException`。
   - `requestId == null` 时，`acquireReady` **不会**经过重试器，防止旧版无幂等后端被重复扣减借号额度。

---

## 6. 生产接入避坑清单

1. **不要在生产客户端直接用 `InMemoryAccountReportStore`**
   - `InMemoryAccountReportStore` 是给单元测试、原型验证或自带 `onDeliver` 的服务端脚本准备的内存实现（吊销 token 仅存小写 SHA-256 十六进制摘要）。
   - 移动端生产环境必须实现真正的持久化 Outbox：`persistOnline` 必须同步落盘成功才返回 `true`，`attemptOnline` 发起一次即时上报，网络失败返回 `ReportDeliveryOutcome.QUEUED` 由后台队列重试。
   - 框架在 OAuth 刷新成功后会在 `NonCancellable` 中先调 `persistOnline`，如果返回 `false`（或抛异常），续期会直接失败而不放行，避免刷新轮转后的唯一有效 `refreshToken` 丢失。
2. **后端鉴权要支持借号方跨 `uid` 上报**
   - 当客户端启用登录态 Bearer 鉴权时，借号方刷新借来的账号后调用上报接口，请求头携带的是**借号方**的令牌，请求体里的 `uid` 是**被借账号**。
   - 后端不能在这类路由上简单做 `body.uid === principal.uid` 一刀切，而应校验「`principal.uid` 确实借过该 `uid`」，并对跨 `uid` 上报忽略借号方提交的会员新鲜度声明。
3. **不要忘记配置 `authFailureClassifier`**
   - 默认值为 `AuthFailureClassifier.NEVER`。如果不配置，本地未满 55 分钟但上游提前失效的 access token 不会触发被动刷新重试。
   - 若基于 OkHttp/Retrofit 的 `HttpException` 读取 `errorBody()?.string()`，注意 `errorBody` 流只能消费一次，且匹配条件必须精确到 OAuth token 过期文案，不要把所有 HTTP 400 都判为过期。
4. **最小权限与凭据脱敏边界**
   - 服务端下发借用账号时应只返回 `access_token`、`refresh_token`、`expires_in` 与最小身份校验字段（`uid` / `is_premium`），**不要下发邮箱、用户名、昵称、头像等号主个人信息**；借号方续期回写时由服务端合并回库保留原号主资料。
   - 业务请求回调 `request { access -> ... }` 仅能看到最小权限的 `BorrowedAccess`（`uid` / `accessToken` / `authorizationHeader()` / `expiresAtMs`），无法读取 `refreshToken` 或宿主 `payload`。
   - `BorrowedAccess.toString()`、`BorrowedAccount.toString()`、`RefreshedTokens.toString()` 均会把 token 替换为 `<redacted>`，`SessionEvent` 所有事件均不含原始 token 或完整账号对象。

---

## 7. Java 互操作范围说明

本库以 **Kotlin Coroutines 为主入口**：

- **纯 Java 可直接流式使用的部分**：不可变配置与值对象及其 Builder / 工厂方法（`BorrowSource` 常量与 `of` / `shaft` / `variant` / `deriveApp` / `builder()`、`DispatchRequest.builder()`、`CacheLookupRequest.builder()`、`CacheStoreRequest.builder(value)`、`SearchCacheFillReceipt.of(...)` / `ofOrNull(...)`、`BorrowedAccess.of(...)`、`NetworkRetryPolicy.builder()`、`BorrowedAccount.builder(payload)`、`RateLimitInfo.builder()`、`RefreshedTokens.builder()`、`Nana7miSessionConfig.builder()`、`Nana7miSessionEngine.builder()` / 构造与 `try-with-resources` 关闭、`FirstPageRequest.builder()`、`NextPageRequest.builder()`、`SessionAccessPolicy.denied(...)`、`MembershipPolicy.attribute` / `merge`、`SearchCacheProtocol`、`SearchCacheFillReceiptStore`、`PixivSearchRouting.decide(...)`、`PixivOAuthFailureMatcher`、`SessionObserver.composite`、`InMemoryAccountReportStore`）。验证见 `src/test/java/ceui/pixiv/nana7mi/session/JavaInteropTest.java`。
- **需要 Kotlin 协程的部分**：`AccountDispatcher.dispatch`、`AccountTokenRefresher.refresh`、`AccountReportStore.*`、`BorrowedPageCache.lookup`（`store` 为同步方法）以及 `BorrowedSession` 的执行方法均为 Kotlin `suspend` 函数，面向 Kotlin 协程调用方设计；从纯 Java 直接调用会暴露 `Continuation` 参数，不建议在纯 Java 代码里直接实现异步端口。

---

## 8. 版本演进与迁移

### 3.0.0 → 3.1.1（完全兼容增量）

- `3.1.1` 开启 `-Xjvm-default=all-compatibility`，使 `FirstPageHooks` / `NextPageHooks`（含新增的 `onBorrowedPageResult`）编译为真 JVM `default` 方法并保留 `DefaultImpls` 桥接，确保未重新编译的 `3.0.0` 二进制与纯 Java 实现都不会触发 `AbstractMethodError`。
- `FirstPageRequest` / `NextPageRequest` / `CacheLookupRequest` / `CacheStoreRequest` 新增 `bypassCache: Boolean = false`（`CacheStoreRequest` 同时透传 `requestId: String? = null`），将「绕过共享缓存并刷新回填」纳入会话编排一等语义。
- `DefaultBorrowedSession` 调整 `BorrowedPageCache.store` 时序为 **`aroundBorrowedRequest` 返回之后、`postProcess` 之前**，消除翻页绕过缓存时「等待遥测核验回调」的竞态与超时风险。
- 新增不可变且日志脱敏的 `SearchCacheFillReceipt`，支持在单次翻页/首屏 `BorrowedPageCache` 实例上按操作粒度持有回填凭证，避免并发同 Key 相互覆盖。
- `FirstPageHooks` / `NextPageHooks` 新增默认空实现回调 `onBorrowedPageResult(fromCache: Boolean)`，统一上报借号页来自缓存还是实时请求。

### 从 2.0.0 迁移到 3.0.0

`3.0.0` 将共享搜索缓存协议（Key / TTL / `next_url` 安全校验 / 一次性回填凭证协调）、借号搜索路由决策与 Pixiv OAuth 400 匹配器下沉至纯 JVM 核心库，并升级 `BorrowedPageCache` 签名以透传 `requesterUid` 与页类型、自动复用引擎 `retryExecutor`：

| 变更点 | 2.0.0 | 3.0.0 |
|---|---|---|
| `BorrowedPageCache.lookup` | `lookup(requestId: String?, source: BorrowSource)` | `lookup(request: CacheLookupRequest)`（含 `requesterUid` / `requestId` / `source` / `page`；`requestId != null` 时由引擎自动有界重试） |
| `BorrowedPageCache.store` | `store(page: T)` | `store(request: CacheStoreRequest<T>)`（含 `requesterUid` / `source` / `page` / `value`） |
| 共享搜索缓存规范 | 宿主各自实现 | `SearchCacheProtocol`（`firstPageKey` / `nextPageKey` / `maxAgeMsFor` / `isSafePixivNextUrl`）+ `SearchCacheFillReceiptStore` |
| 搜索借号路由决策 | 宿主各自编写 | `PixivSearchRouting.decide(...)` + `PixivSearchSorts` |
| Pixiv OAuth 400 过期识别 | 宿主手写字符串匹配 | `PixivOAuthFailureMatcher.classifier(...)` / `isAccessTokenExpired(...)` |

### 历史迁移：1.0.0 → 2.0.0

`2.0.0` 引入了强制来源归属与最小权限凭据视图，升级时需同步调整以下 5 处签名：

| 变更点 | 1.0.0 | 2.0.0 |
|---|---|---|
| 引擎配置 | 无来源字段 | **必填** `borrowSource = BorrowSource.SHAFT_GITHUB_RELEASE`（或 `BorrowSource.of("...")`） |
| `AccountDispatcher` | `dispatch(requesterUid: Long, requestId: String?)` | `dispatch(request: DispatchRequest)`（含 `requesterUid` / `requestId` / `source`） |
| `BorrowedPageCache` | `lookup(requestId: String?)` | `lookup(requestId: String?, source: BorrowSource)` |
| 请求回调参数 | `request { account: BorrowedAccount<A> -> ... }` | `request { access: BorrowedAccess -> ... }`（`executeFirstPage` / `executeNextPage` / `executeWithRefresh`） |
| 观测事件 | `FetchStarted` / `FetchCompleted` / `PaidRequestIdRejected` / `CachedCursorBorrowStarted` 无 `source` | 以上 4 个 `SessionEvent` 新增 `val source: BorrowSource` |

---

## 9. 本地构建与测试

```bash
./gradlew test
./gradlew publishToMavenLocal
```

## License

MIT
