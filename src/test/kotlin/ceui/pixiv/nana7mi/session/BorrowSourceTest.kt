package ceui.pixiv.nana7mi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BorrowSourceTest {

    @Test
    fun `predefined Shaft variants share shaft app and match exact platform slugs`() {
        assertEquals("shaft-github-debug", BorrowSource.SHAFT_GITHUB_DEBUG.id)
        assertEquals("shaft", BorrowSource.SHAFT_GITHUB_DEBUG.app)
        assertTrue(BorrowSource.SHAFT_GITHUB_DEBUG.isApp("shaft"))

        assertEquals("shaft-github-release", BorrowSource.SHAFT_GITHUB_RELEASE.id)
        assertEquals("shaft", BorrowSource.SHAFT_GITHUB_RELEASE.app)

        assertEquals("shaft-google-debug", BorrowSource.SHAFT_GOOGLE_DEBUG.id)
        assertEquals("shaft", BorrowSource.SHAFT_GOOGLE_DEBUG.app)

        assertEquals("shaft-google-release", BorrowSource.SHAFT_GOOGLE_RELEASE.id)
        assertEquals("shaft", BorrowSource.SHAFT_GOOGLE_RELEASE.app)

        assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, BorrowSource.shaft("GitHub", "Release"))
        assertEquals(BorrowSource.SHAFT_GOOGLE_DEBUG, BorrowSource.of("SHAFT-GOOGLE-DEBUG"))
    }

    @Test
    fun `third party apps keep hyphenated app names unless an explicit app family is supplied`() {
        val pixez = BorrowSource.of("pixez")
        assertEquals("pixez", pixez.id)
        assertEquals("pixez", pixez.app)
        assertFalse(pixez.isApp("shaft"))

        val viewer = BorrowSource.of("pixiv-viewer-app")
        assertEquals("pixiv-viewer-app", viewer.id)
        assertEquals("pixiv-viewer-app", viewer.app)

        val pixezIos = BorrowSource.variant("pixez", "ios", "release")
        assertEquals("pixez-ios-release", pixezIos.id)
        assertEquals("pixez", pixezIos.app)
        assertTrue(pixezIos.isApp("PIXEZ"))

        val custom = BorrowSource.of("pixiv-viewer-app-beta", app = "pixiv-viewer-app")
        assertEquals("pixiv-viewer-app-beta", custom.id)
        assertEquals("pixiv-viewer-app", custom.app)
    }

    @Test
    fun `shaft prefixed ids reject non-shaft owning app`() {
        val error = runCatching {
            BorrowSource.of("shaft-github-release", app = "pixez")
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `invalid slugs are rejected and valid builder round trips`() {
        for (bad in listOf("", "   ", "-leading", "has space", "bad/slash", "a".repeat(65))) {
            assertTrue("expected rejection for '$bad'", runCatching { BorrowSource.of(bad) }.isFailure)
        }

        val built = BorrowSource.create {
            id = "  Shaft-GitHub-Release  "
        }
        assertEquals(BorrowSource.SHAFT_GITHUB_RELEASE, built)
        assertEquals(built, built.newBuilder().build())
    }

    @Test
    fun `engine config requires borrowSource to be configured`() {
        val error = runCatching {
            Nana7miSessionConfig.create<TestPayload> {
                dispatcher = AccountDispatcher { AcquireResult.NoAccount }
                tokenRefresher = AccountTokenRefresher { _, _ -> TokenRefreshOutcome.Failed(RuntimeException()) }
                payloadUpdater = TestPayloadUpdater
                reportStore = FakeAccountReportStore()
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("borrowSource"))
    }
}
