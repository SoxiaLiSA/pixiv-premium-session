# pixiv-premium-session

[![JitPack](https://jitpack.io/v/SoxiaLiSA/pixiv-premium-session.svg)](https://jitpack.io/#SoxiaLiSA/pixiv-premium-session)

Kotlin/JVM 库，为 Pixiv 客户端提供 Premium 搜索会话的获取、自动续期、共享搜索缓存与翻页管理，支持直接对接 [PixShaft 开发者平台](https://pixshaft.com/developer)，也支持自定义后端。[Pixiv-Shaft 项目](https://github.com/CeuiLiSA/Pixiv-Shaft)

## 安装

在 `settings.gradle.kts` 中配置仓库：

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

在模块的 `build.gradle.kts` 中添加依赖（仅依赖 `kotlinx-coroutines-core`，无其他第三方库冲突）：

```kotlin
dependencies {
    implementation("com.github.SoxiaLiSA:pixiv-premium-session:3.3.0")
}
```

支持 JVM 11+ 和 Android API 21+。在 Android API 21–25 使用涉及 `LocalDate` 的缓存方法时，需开启 `coreLibraryDesugaring`。

## 快速接入

### 1. 初始化客户端

在进程内复用一个 `PixShaftBorrowClient` 实例即可，SDK 会自动完成会话鉴权、令牌续期、本地持久化以及上游凭据过期后的自动刷新与重试：

```kotlin
import ceui.pixiv.nana7mi.session.*
import java.io.File

// 进程级单例
val client = PixShaftBorrowClient.create {
    clientId = BuildConfig.PIXSHAFT_CLIENT_ID
    clientSecret = BuildConfig.PIXSHAFT_CLIENT_SECRET
    borrowSource = BorrowSource.variant("my-app", "release")
    appVersion = BuildConfig.VERSION_NAME
    appChannel = if (BuildConfig.DEBUG) "debug" else "release"
    // Android 推荐传入 noBackupFilesDir，用于本地持久化会话状态
    storageDirectory = File(context.noBackupFilesDir, "pixiv-premium-session")
    // 识别 Pixiv API 返回的 HTTP 400 OAuth 过期错误，触发自动刷新并重试一次
    authFailureClassifier = PixivOAuthFailureMatcher.classifier(
        httpStatus = { (it as? retrofit2.HttpException)?.code() },
        errorBody = { (it as retrofit2.HttpException).response()?.errorBody()?.string() },
    )
    // 可选：提取上游 HTTP 状态码供借号遥测排障
    telemetryErrorClassifier = BorrowTelemetryErrorClassifier.create(
        httpStatus = { (it as? retrofit2.HttpException)?.code() },
    )
}
```

- `clientId` 和 `clientSecret` 在 [PixShaft 开发者平台](https://pixshaft.com/developer) 创建应用后获取；`borrowSource` 填写你的应用标识（不能使用保留名 `shaft`）。
- 如果应用对 Pixiv 或后端请求有自定义 OkHttp、代理或直连策略，可通过 `httpTransport` / `pixivHttpTransport` 注入自定义 [`PixShaftHttpTransport`](src/main/kotlin/ceui/pixiv/nana7mi/session/PixShaftHttpTransport.kt)，或直接配置 `tokenRefresher`。
- 应用退出登录或销毁时，可分别调用 `client.logout()` 与 `client.close()`。

### 2. 发起搜索与翻页

每次发起新的搜索时调用 `client.newSession()` 与 `client.beginTelemetryFlow(...)`，该次搜索的首屏与后续翻页复用同一份会话与遥测流实例：

```kotlin
val session = client.newSession()
val telemetryFlow = client.beginTelemetryFlow(
    requesterUid = currentPixivUid,
    contentType = SearchCacheKind.ILLUST,
    query = query,
)

val firstPage: SearchPage = session.executeFirstPage {
    requesterUid = currentPixivUid
    hooks = telemetryFlow.firstPageHooks()
    fallback { previewSearch(query) }
    request { access -> officialSearch(query, access.authorizationHeader()) }
}

// 翻页复用同一会话与遥测流；nextUrl 取自上一页响应
require(SearchCacheProtocol.isSafePixivNextUrl(nextUrl))
val nextPage: SearchPage = session.executeNextPage {
    requesterUid = currentPixivUid
    hooks = telemetryFlow.nextPageHooks()
    directRequest { nextPageWithOwnToken(nextUrl) }
    endPagination { SearchPage.emptyTerminal() }
    request { access -> officialNextPage(nextUrl, access.authorizationHeader()) }
}
```

- 绑定 `telemetryFlow.firstPageHooks()` / `telemetryFlow.nextPageHooks()` 后，SDK 会自动完成 `flow_started`、`request`（首屏 / 翻页 / 缓存命中 / 降级）与 `flow_terminal` 的批量上报、本地落盘重试以及退出登录前的刷新，不影响正常搜索链路。
- 如需自定义额外回调，可传入委托：`telemetryFlow.firstPageHooks(customHooks)`。

- `request` 回调仅接收最小权限的 `BorrowedAccess`（包含 `uid`、`accessToken`、`expiresAtMs`），调用 `access.authorizationHeader()` 即可作为 `Authorization` 请求头发送。
- `fallback` 在 Premium 会话暂不可用时触发降级（如走预览搜索）；`directRequest` 在当前会话走自有账号时继续翻页；`endPagination` 在翻页过程中会话失效时平滑结束分页。
- 如需按用户会员状态、排序方式和收藏数区间自动分流，可配合 [`PixivSearchRouting.decide(...)`](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivSearchRouting.kt) 使用。

## 接入搜索缓存

`executeFirstPage` 和 `executeNextPage` 都支持可选的 `cache` 参数，用于在发起上游 Pixiv 请求前先查询一级共享搜索缓存，加快常见搜索与翻页的响应速度。

### 1. 生成缓存 Key 与有效期

通过 [`SearchCacheProtocol`](src/main/kotlin/ceui/pixiv/nana7mi/session/SearchCacheProtocol.kt) 生成规范化的 SHA-256 Key 和缓存有效期：

```kotlin
import java.time.LocalDate

// 首屏 Key：保留参数顺序，值为 null 的条目会自动跳过
val firstKey = SearchCacheProtocol.firstPageKey(
    kind = SearchCacheKind.ILLUST, // 小说使用 SearchCacheKind.NOVEL
    params = listOf(
        "word" to query,
        "sort" to sortType,
        "start_date" to startDate,
        "end_date" to endDate,
        "search_target" to searchTarget,
        "bookmark_num_min" to bookmarkMin,
        "bookmark_num_max" to bookmarkMax,
        "lang" to lang,
        "search_ai_type" to searchAiType,
    ),
)

// 根据排序方式和日期区间自动计算有效期（30 分钟 ~ 7 天）
val maxAgeMs = SearchCacheProtocol.maxAgeMsFor(
    sortType = sortType,
    startDate = startDate,
    endDate = endDate,
    today = LocalDate.now(),
)
```

- **Key 规范**：`params` 应覆盖发往 Pixiv 搜索接口的全部实际查询参数，避免不同筛选条件命中同一条缓存。为了与其他客户端共享缓存，参数名与顺序建议遵循 Pixiv 接口规范：
  - 插画（`ILLUST`）：`word`、`sort`、`start_date`、`end_date`、`search_target`、`bookmark_num_min`、`bookmark_num_max`、`tool`、`lang`、`search_ai_type`、`include_potential_violation_works`、`ratio`、`content_type`、`width_min`、`width_max`、`height_min`、`height_max`。
  - 小说（`NOVEL`）：`word`、`sort`、`start_date`、`end_date`、`search_target`、`title_fallback`、`bookmark_num_min`、`bookmark_num_max`、`genre`、`lang`、`search_ai_type`、`include_potential_violation_works`、`is_original_only`、`is_replaceable_only`、`text_length_min`、`text_length_max`、`word_count_min`、`word_count_max`、`reading_time_min`、`reading_time_max`。
- **翻页 Key**：直接传入上一页返回的 `next_url` 调用 `SearchCacheProtocol.nextPageKey(kind, nextUrl)`。
- **有效期常量**：如不需要按日期区间动态计算（或 Android API 21–25 未开启 `coreLibraryDesugaring`），可直接传入 `SearchCacheProtocol.MAX_AGE_FRESH_MS`（30 分钟）或 `SearchCacheProtocol.MAX_AGE_STABLE_MS`（7 天）。

### 2. 绑定到首屏与翻页请求

使用 `client.searchCache(...)` 创建只读共享缓存适配器，传入 `executeFirstPage` 和 `executeNextPage` 即可：

```kotlin
fun decodeCachedPage(pageJson: String): SearchPage? {
    // 使用宿主自己的 JSON 库解析（Gson / Moshi / kotlinx.serialization 等）
    val page = runCatching { parseSearchPage(pageJson) }.getOrNull() ?: return null
    // 校验 nextUrl，仅允许 https://app-api.pixiv.net，防止不可信链接携带鉴权头
    if (!SearchCacheProtocol.isSafePixivNextUrl(page.nextUrl)) return null
    return page
}

// 首屏：先查缓存，未命中再走实时请求
val firstPage: SearchPage = session.executeFirstPage {
    requesterUid = currentPixivUid
    bypassCache = isPullToRefresh // 下拉强制刷新时设为 true，跳过缓存拉取最新结果
    cache = client.searchCache(
        kind = SearchCacheKind.ILLUST,
        key = firstKey,
        maxAgeMs = maxAgeMs,
    ) { pageJson -> decodeCachedPage(pageJson) }
    hooks = object : FirstPageHooks {
        override fun onBorrowedPageResult(fromCache: Boolean) {
            // 可选：感知本页来自缓存还是实时请求
        }
    }
    fallback { previewSearch(query) }
    request { access -> officialSearch(query, access.authorizationHeader()) }
}

// 翻页：同样支持先查缓存，未命中时自动切换到实时 Premium 会话继续翻页
require(SearchCacheProtocol.isSafePixivNextUrl(nextUrl))
val nextPage: SearchPage = session.executeNextPage {
    requesterUid = currentPixivUid
    cache = client.searchCache(
        kind = SearchCacheKind.ILLUST,
        key = SearchCacheProtocol.nextPageKey(SearchCacheKind.ILLUST, nextUrl),
        maxAgeMs = maxAgeMs,
    ) { pageJson -> decodeCachedPage(pageJson) }
    directRequest { nextPageWithOwnToken(nextUrl) }
    endPagination { SearchPage.emptyTerminal() }
    request { access -> officialNextPage(nextUrl, access.authorizationHeader()) }
}
```

- **故障隔离**：`parsePage` 返回 `null`，或缓存查询出现网络、解析异常时，SDK 会自动降级为未命中并继续发起实时请求，不会影响正常搜索。
- **自定义缓存**：如果除了只读共享缓存外，还需要本地内存/磁盘缓存或自有服务端写回缓存，可自行实现 [`BorrowedPageCache`](src/main/kotlin/ceui/pixiv/nana7mi/session/SessionPorts.kt) 并传给 `cache`（SDK 会在实时请求成功后自动回调 `store`）。

## 自定义后端接入

如需对接自有服务端，或像 Pixiv-Shaft 一样完全接管底层网络与持久化适配器，可以直接构造 `Nana7miSessionEngine`（兼容 3.1.x）：

```kotlin
val engine = Nana7miSessionEngine.create {
    borrowSource("my-app")
    dispatcher = sessionDispatcher
    tokenRefresher = oauthRefresher
    payloadUpdater = accountUpdater
    reportStore = durableStore
    authFailureClassifier = oauthErrorClassifier
}
```

## 参考

- [客户端配置](src/main/kotlin/ceui/pixiv/nana7mi/session/PixShaftBorrowClient.kt)
- [自定义 HTTP 传输层](src/main/kotlin/ceui/pixiv/nana7mi/session/PixShaftHttpTransport.kt)
- [搜索路由与回退策略](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivSearchRouting.kt)
- [共享缓存键、TTL 和安全校验](src/main/kotlin/ceui/pixiv/nana7mi/session/SearchCacheProtocol.kt)
- [会话状态和翻页回调](src/main/kotlin/ceui/pixiv/nana7mi/session/BorrowedSession.kt)
- [底层扩展接口](src/main/kotlin/ceui/pixiv/nana7mi/session/SessionPorts.kt)

运行测试：`./gradlew test`；本地发布：`./gradlew publishToMavenLocal`。

[MIT License](LICENSE)
