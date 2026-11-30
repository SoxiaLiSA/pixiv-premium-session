# pixiv-premium-session

[![JitPack](https://jitpack.io/v/SoxiaLiSA/pixiv-premium-session.svg)](https://jitpack.io/#SoxiaLiSA/pixiv-premium-session)

Kotlin/JVM 库，负责 Pixiv Premium 会话的获取、续期和搜索翻页。宿主提供 HTTP 客户端、鉴权和持久化实现。 [Pixiv-Shaft 项目](https://github.com/CeuiLiSA/Pixiv-Shaft)

## API 地址

| 配置 | Pixshaft 生产环境 |
| --- | --- |
| Base URL | `https://pixshaft.com/` |
| 下发 Premium 会话 | `POST /v1/account/nana7mi` |

宿主在 `AccountDispatcher` 中调用该接口并按服务端要求完成鉴权。用 Retrofit 时，将上面的 Base URL 传给 `baseUrl(...)`，接口标注为 `@POST("v1/account/nana7mi")`。接入自有后端时，使用对应的地址和路径。

## 安装

在 `settings.gradle.kts` 配置仓库。

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

在模块的 `build.gradle.kts` 添加依赖。

```kotlin
dependencies {
    implementation("com.github.SoxiaLiSA:pixiv-premium-session:3.1.1")
}
```

支持 JVM 11+ 和 Android API 21+。在 Android API 21–25 使用涉及 `LocalDate` 的缓存方法时，需开启 `coreLibraryDesugaring`。

## Kotlin 接入

进程内复用一个引擎。下面的适配器由宿主实现。 [接口定义](src/main/kotlin/ceui/pixiv/nana7mi/session/SessionPorts.kt)

```kotlin
import ceui.pixiv.nana7mi.session.*

fun <A : Any> createEngine(
    appId: String,
    sessionDispatcher: AccountDispatcher<A>,
    oauthRefresher: AccountTokenRefresher,
    accountUpdater: AccountPayloadUpdater<A>,
    durableStore: AccountReportStore<A>,
    oauthErrorClassifier: AuthFailureClassifier,
): Nana7miSessionEngine<A> = Nana7miSessionEngine.create {
    borrowSource(appId)
    dispatcher = sessionDispatcher
    tokenRefresher = oauthRefresher
    payloadUpdater = accountUpdater
    reportStore = durableStore
    authFailureClassifier = oauthErrorClassifier
}
```

- `dispatcher` 将服务端响应映射成 `AcquireResult`。来源取自 `request.source`，可随 `X-Borrow-Source` 和 `X-Borrow-App` 请求头发送。
- `tokenRefresher` 独立续期，保留宿主当前登录态。`payloadUpdater` 合并刷新结果，`reportStore` 先持久化新凭据，再尝试上报。
- `authFailureClassifier` 识别上游 token 过期并触发续期。 [`PixivOAuthFailureMatcher`](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivOAuthFailureMatcher.kt)

每次新搜索调用 `engine.newSession()`。该搜索的首屏和翻页复用同一会话，以下业务请求由宿主提供。

```kotlin
val session = engine.newSession()

val firstPage: SearchPage = session.executeFirstPage {
    requesterUid = viewerUid
    fallback { previewSearch(query) }
    request { access -> officialSearch(query, access.authorizationHeader()) }
}

// 界面请求下一页时调用。nextUrl 取自当前页。
require(SearchCacheProtocol.isSafePixivNextUrl(nextUrl))
val nextPage: SearchPage = session.executeNextPage {
    requesterUid = viewerUid
    directRequest { nextPageWithOwnToken(nextUrl) }
    endPagination { SearchPage.emptyTerminal() }
    request { access -> officialNextPage(nextUrl, access.authorizationHeader()) }
}
```

业务回调只接收 `BorrowedAccess`，其中包含访问令牌、账号 UID 和过期时间。

## 参考

- [搜索路由与回退策略](src/main/kotlin/ceui/pixiv/nana7mi/session/PixivSearchRouting.kt)
- [共享缓存键、TTL 和回填协议](src/main/kotlin/ceui/pixiv/nana7mi/session/SearchCacheProtocol.kt)
- [会话状态和翻页回调](src/main/kotlin/ceui/pixiv/nana7mi/session/BorrowedSession.kt)
- [版本迁移与 Java 兼容性](https://github.com/SoxiaLiSA/pixiv-premium-session/blob/3.1.1/README.md#8-版本演进与迁移)

运行测试使用 `./gradlew test`。本地发布使用 `./gradlew publishToMavenLocal`。

[MIT License](LICENSE)
