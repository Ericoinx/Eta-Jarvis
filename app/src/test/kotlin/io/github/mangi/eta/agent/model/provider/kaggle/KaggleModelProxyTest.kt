package io.github.mangi.eta.agent.model.provider.kaggle

import io.github.mangi.eta.data.provider.BuiltinProviders
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KaggleModelProxyTest {
    private var mints = 0
    private var now = 1_000_000L

    @Before
    fun setUp() {
        KaggleModelProxy.persist = false
        KaggleModelProxy.clock = { now }
        KaggleModelProxy.mint = { apiToken ->
            mints++
            """{"token":"proxy-$mints-${apiToken.takeLast(4)}","baseUri":"https://mp-staging.kaggle.net/models","expiryTime":"1970-01-01T01:16:40Z"}"""
        }
        KaggleModelProxy.resetForTest()
    }

    @After
    fun tearDown() {
        KaggleModelProxy.resetForTest()
        KaggleModelProxy.persist = true
        KaggleModelProxy.clock = System::currentTimeMillis
    }

    @Test
    fun parsesMintResponseAndAppendsOpenApiPath() {
        val session = KaggleModelProxy.parseMintResponse(
            """{"token":"t","baseUri":"https://mp-staging.kaggle.net/models","expiryTime":"2026-12-24T05:18:54.459842600Z"}""",
            0L,
        )
        assertEquals("t", session.token)
        assertEquals("https://mp-staging.kaggle.net/models/openapi/v1", session.baseUrl)
        assertEquals(java.time.Instant.parse("2026-12-24T05:18:54.459842600Z").toEpochMilli(), session.expiresAtMs)
        assertEquals("https://mp-staging.kaggle.net/models/openapi/v1/chat/completions", KaggleModelProxy.chatCompletionsUrl(session))
    }

    @Test
    fun usesReturnedBaseUriWhenItDiffers() {
        assertEquals("https://other.kaggle.net/x/openapi/v1", KaggleModelProxy.openApiBase("https://other.kaggle.net/x/"))
        assertEquals("https://other.kaggle.net/x/openapi/v1", KaggleModelProxy.openApiBase("https://other.kaggle.net/x/openapi/v1"))
        assertEquals(KaggleModelProxy.DEFAULT_BASE_URL, KaggleModelProxy.openApiBase(""))
        assertEquals(KaggleModelProxy.DEFAULT_BASE_URL, KaggleModelProxy.openApiBase("http://insecure.example/models"))
    }

    @Test
    fun cachesUntilTenMinutesBeforeExpiryThenRefreshes() {
        // expiry 4_600_000 ms; refresh window starts at 4_000_000 ms.
        val first = KaggleModelProxy.session("KGAT_test_abcd")
        assertEquals(1, mints)
        now = 3_999_000L
        assertEquals(first, KaggleModelProxy.session("KGAT_test_abcd"))
        assertEquals(1, mints)
        now = 4_000_001L
        val refreshed = KaggleModelProxy.session("KGAT_test_abcd")
        assertEquals(2, mints)
        assertNotEquals(first.token, refreshed.token)
    }

    @Test
    fun forcedRefreshAndTokenChangeMintAgain() {
        KaggleModelProxy.session("KGAT_one_1111")
        KaggleModelProxy.session("KGAT_one_1111", forceRefresh = true)
        assertEquals(2, mints)
        KaggleModelProxy.session("KGAT_two_2222")
        assertEquals(3, mints)
    }

    @Test
    fun recognizesKaggleProviders() {
        assertTrue(KaggleModelProxy.isKaggle(BuiltinProviders.KAGGLE_ID, ""))
        assertTrue(KaggleModelProxy.isKaggle("custom", "https://mp-staging.kaggle.net/models/openapi/v1"))
        assertFalse(KaggleModelProxy.isKaggle("custom", "https://api.openai.com/v1"))
        assertFalse(KaggleModelProxy.isKaggle("custom", "https://kaggle.net.evil.example/v1"))
    }

    @Test
    fun builtinKaggleProviderTalksStraightToKaggle() {
        val provider = BuiltinProviders.providerById(BuiltinProviders.KAGGLE_ID)!!
        assertEquals("Kaggle (direct)", provider.name)
        assertEquals(KaggleModelProxy.DEFAULT_BASE_URL, provider.baseUrl)
        assertTrue(provider.models.isNotEmpty())
        assertEquals(provider.models.size, provider.models.map { it.id }.toSet().size)
    }
}
