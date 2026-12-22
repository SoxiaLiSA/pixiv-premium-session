# pixiv-premium-session

[![JitPack](https://jitpack.io/v/SoxiaLiSA/pixiv-premium-session.svg)](https://jitpack.io/#SoxiaLiSA/pixiv-premium-session)

Kotlin/JVM 库，负责 Pixiv Premium 借号会话的鉴权、获取、续期、共享缓存查询与搜索翻页。支持直接接入 PixShaft 开发者平台开箱即用，也支持自定义后端与适配器。 [Pixiv-Shaft 项目](https://github.com/CeuiLiSA/Pixiv-Shaft)

## 接入前提（使用 PixShaft 托管号池）

无需自建服务端，也无需准备会员号池：

1. 在 [PixShaft 开发者平台](https://pixshaft.com/developer) 注册账号并创建应用，获取应用的 `API Key`（`client_id`）和 `API Secret`（`client_secret`）。
2. 联系 PixShaft 团队为该应用开通 **Premium 借号能力**（配置应用标识、每日借号配额与速率上限）。
3. 开源客户端请将 `client_id` / `client_secret` 注入到 Release CI 构建配置（例如 `BuildConfig`），不要直接提交到公开仓库。

### 生产 API 端点（内置，无需手动编写）

| 能力 | PixShaft 生产地址 |
| --- | --- |
| Base URL | `https://pixshaft.com/` |
| 受限借号会话签发 / 续期 / 注销 | `POST /v1/borrow/session` · `/v1/borrow/token` · `/v1/borrow/logout` |
| 下发 Premium 会话 / 额度查询 | `POST /v1/account/nana7mi` · `/v1/account/nana7mi/quota` |
| 刷新回传 / 失效隔离 / 共享缓存查询 | `POST /v1/account/online` · `/v1/account/nana7mi/invalid` · `/v1/account/nana7mi/search-cache/lookup` |

## 安装

在 `settings.gradle.kts` 配置仓库：

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

在模块的 `build.gradle.kts` 添加依赖（仅依赖 `kotlinx-coroutines-core`，无其他第三方库冲突）：

```kotlin
dependencies {
    implementation("com.github.SoxiaLiSA:pixiv-premium-session:3.2.0")
}
```

支持 JVM 11+ 和 Android API 21+。在 Android API 21–25 使用涉及 `LocalDate` 的缓存方法时，需开启 `coreLibraryDesugaring`。

## 开箱即用接入（推荐，3.2.0+）

进程内复用一个 `PixShaftBorrowClient`。客户端会自动完成：
- 使用开发者平台凭证换取受限借号令牌（`ps_borrow_at_*`）并单并发自动续期；
- 借号、自动刷新过期 Pixiv OAuth 凭据并持久化回传 `/v1/account/online` 与 `/v1/account/nana7mi/invalid`；
- 按你的应用标识自动附带 `X-Borrow-Source` / `X-Borrow-App`；
- 可选接入只读一级共享搜索缓存（热门词直接命中，不消耗号池）。

```kotlin
import ceui.pixiv.nana7mi.session.*
import java.io.File

// 进程级单例
val borrowClient = PixShaftBorrowClient.create {
    clientId = BuildConfig.PIXSHAFT_CLIENT_ID
    clientSecret = BuildConfig.PIXSHAFT_CLIENT_SECRET
    borrowSource = BorrowSource.variant("pexiov", "release")
    // Android 推荐传 noBackupFilesDir，用于持久化 device_id、会话令牌与刷新回传 outbox
    storageDirectory = File(context.noBackupFilesDir, "pixshaft-borrow")
    // 识别上游 Pixiv API 返回的 HTTP 400 OAuth 过期，触发自动刷新并重放一次
    authFailureClassifier = PixivOAuthFailureMatcher.classifier(
        httpStatus = { (it as? retrofit2.HttpException)?.code() },
        errorBody = { (it as retrofit2.HttpException).response()?.errorBody()?.string() },
    )
    // 可选：如果你的 App 对 oauth.secure.pixiv.net 有自定义直连/代理，可注入 pixivHttpTransport 或自定义 tokenRefresher
}
```

每次发起新的热度排序搜索时调用 `borrowClient.newSession()`：

```kotlin
val session = borrowClient.newSession()

val firstPage: SearchPage = session.executeFirstPage {
    requesterUid = currentPixivUid
    // 可选：先查 PixShaft 共享搜索缓存（命中直接返回，省额度/更快）
    cache = borrowClient.searchCache(
        kind = SearchCacheKind.ILLUST,
        key = cacheKey,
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

业务回调只接收最小权限的 `BorrowedAccess`（仅含 `uid`、`accessToken`、`expiresAtMs`）。查询当前免费额度可调用 `borrowClient.queryQuota(currentPixivUid)`；应用退出登录时可调用 `borrowClient.logout()`。

## 自定义后端 / 高级接入

如果你对接自有号池后端或像 Pixiv-Shaft 一样复用宿主自定义网络栈，仍然可以直接构造底层 `Nana7miSessionEngine`（100% 兼容 3.1.x）：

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

- [开箱即用客户端配置](src/main/kotlin/ceui/pixiv/nana7mi/session/PixShaftBorrowClient.kt)
- [搜索路由与回退策略](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivSearchRouting.kt)
- [共享缓存键、TTL 和回填协议](src/main/kotlin/ceui/pixiv/nana7mi/session/SearchCacheProtocol.kt)
- [会话状态和翻页回调](src/main/kotlin/ceui/pixiv/nana7mi/session/BorrowedSession.kt)
- [接口定义](src/main/kotlin/ceui/pixiv/nana7mi/session/SessionPorts.kt)

运行测试使用 `./gradlew test`。本地发布使用 `./gradlew publishToMavenLocal`。

[MIT License](LICENSE)
