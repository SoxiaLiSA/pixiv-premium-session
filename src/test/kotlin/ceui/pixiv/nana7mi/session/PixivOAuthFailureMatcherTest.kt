package ceui.pixiv.nana7mi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PixivOAuthFailureMatcherTest {

    private class FakeHttpException(
        val status: Int,
        val bodyProvider: () -> String?,
    ) : RuntimeException("HTTP $status")

    @Test
    fun `matches HTTP 400 with Pixiv OAuth process or invalid refresh token messages`() {
        assertTrue(
            PixivOAuthFailureMatcher.isAccessTokenExpired(
                400,
                """{"error":{"message":"Error occurred at the OAuth process"}}""",
            ),
        )
        assertTrue(
            PixivOAuthFailureMatcher.isAccessTokenExpired(
                400,
                """{"error":"Invalid refresh token"}""",
            ),
        )
        assertFalse(
            PixivOAuthFailureMatcher.isAccessTokenExpired(
                400,
                """{"error":"Invalid value"}""",
            ),
        )
        assertFalse(
            PixivOAuthFailureMatcher.isAccessTokenExpired(
                401,
                """{"error":"Error occurred at the OAuth process"}""",
            ),
        )
        assertFalse(PixivOAuthFailureMatcher.isAccessTokenExpired(400, null))
    }

    @Test
    fun `classifier walks cause chain and lazily reads errorBody only for HTTP 400`() {
        var bodyReadCount = 0
        val classifier = PixivOAuthFailureMatcher.classifier(
            httpStatus = { (it as? FakeHttpException)?.status },
            errorBody = {
                bodyReadCount++
                (it as FakeHttpException).bodyProvider()
            },
        )

        // Non-400 must never consume errorBody
        val http401 = FakeHttpException(401) { PixivOAuthFailureMatcher.OAUTH_PROCESS_ERROR }
        assertFalse(classifier.isAccessTokenExpired(http401))
        assertEquals(0, bodyReadCount)

        // Wrapped 400 matches and reads body once
        val wrapped400 = RuntimeException(
            "outer",
            FakeHttpException(400) { """{"error":{"message":"Error occurred at the OAuth process"}}""" },
        )
        assertTrue(classifier.isAccessTokenExpired(wrapped400))
        assertEquals(1, bodyReadCount)

        // Body read exception degrades cleanly to false
        val brokenBody400 = FakeHttpException(400) { throw IllegalStateException("stream closed") }
        assertFalse(classifier.isAccessTokenExpired(brokenBody400))
        assertEquals(2, bodyReadCount)

        // Non-HTTP error returns false
        assertFalse(classifier.isAccessTokenExpired(IllegalArgumentException("plain")))
        assertEquals(2, bodyReadCount)
    }
}
