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
    implementation("com.github.SoxiaLiSA:pixiv-premium-session:3.2.0")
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
    // Android 推荐传入 noBackupFilesDir，用于本地持久化会话状态
    storageDirectory = File(context.noBackupFilesDir, "pixiv-premium-session")
    // 识别 Pixiv API 返回的 HTTP 400 OAuth 过期错误，触发自动刷新并重试一次
    authFailureClassifier = PixivOAuthFailureMatcher.classifier(
        httpStatus = { (it as? retrofit2.HttpException)?.code() },
        errorBody = { (it as retrofit2.HttpException).response()?.errorBody()?.string() },
    )
}
```

- `clientId` 和 `clientSecret` 在 [PixShaft 开发者平台](https://pixshaft.com/developer) 创建应用后获取；`borrowSource` 填写你的应用标识（不能使用保留名 `shaft`）。
- 如果应用对 Pixiv 或后端请求有自定义 OkHttp、代理或直连策略，可通过 `httpTransport` / `pixivHttpTransport` 注入自定义 [`PixShaftHttpTransport`](src/main/kotlin/ceui/pixiv/nana7mi/session/PixShaftHttpTransport.kt)，或直接配置 `tokenRefresher`。
- 应用退出登录或销毁时，可分别调用 `client.logout()` 与 `client.close()`。

### 2. 发起搜索与翻页

每次发起新的搜索时调用 `client.newSession()`，该次搜索的首屏与后续翻页复用同一个会话实例：

```kotlin
val session = client.newSession()

val firstPage: SearchPage = session.executeFirstPage {
    requesterUid = currentPixivUid
    // 可选：先查共享搜索缓存，命中直接返回（params 需包含发往 Pixiv 的全部查询参数）
    cache = client.searchCache(
        kind = SearchCacheKind.ILLUST,
        key = SearchCacheProtocol.firstPageKey(
            kind = SearchCacheKind.ILLUST,
            params = listOf(
                "word" to query,
                "sort" to PixivSearchSorts.POPULAR_DESC,
            ),
        ),
        maxAgeMs = SearchCacheProtocol.MAX_AGE_STABLE_MS,
    ) { pageJson -> parseSearchPage(pageJson) }
    fallback { previewSearch(query) }
    request { access -> officialSearch(query, access.authorizationHeader()) }
}

// 翻页复用同一会话；nextUrl 取自上一页响应
require(SearchCacheProtocol.isSafePixivNextUrl(nextUrl))
val nextPage: SearchPage = session.executeNextPage {
    requesterUid = currentPixivUid
    directRequest { nextPageWithOwnToken(nextUrl) }
    endPagination { SearchPage.emptyTerminal() }
    request { access -> officialNextPage(nextUrl, access.authorizationHeader()) }
}
```

- `request` 回调仅接收最小权限的 `BorrowedAccess`（包含 `uid`、`accessToken`、`expiresAtMs`），调用 `access.authorizationHeader()` 即可作为 `Authorization` 请求头发送。
- `fallback` 在 Premium 会话暂不可用时触发降级（如走预览搜索）；`directRequest` 在当前会话走自有账号时继续翻页；`endPagination` 在翻页过程中会话失效时平滑结束分页。
- 如需按用户会员状态、排序方式和收藏数区间自动分流，可配合 [`PixivSearchRouting.decide(...)`](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivSearchRouting.kt) 使用。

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
