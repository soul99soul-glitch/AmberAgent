package app.amber.feature.macgateway

import app.amber.feature.voice.CloudTtsException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPolishGuardsTest {
    @Test
    fun `mac gateway HTTP fallback messages are human readable and omit raw status codes`() {
        val codes = listOf(400, 403, 404, 408, 409, 429, 500, 502, 503)
        for (code in codes) {
            val message = MacGatewayClient.humanReadableHttpFallback(code)
            assertTrue("Fallback for $code should not be blank", message.isNotBlank())
            assertFalse("Fallback for $code should not expose raw HTTP code: $message", message.contains("HTTP "))
        }
        assertTrue(MacGatewayClient.humanReadableHttpFallback(403).contains("权限"))
        assertTrue(MacGatewayClient.humanReadableHttpFallback(409).contains("更新"))
        assertTrue(MacGatewayClient.humanReadableHttpFallback(503).contains("暂时不可用"))
    }

    @Test
    fun `cloud tts http error messages are human readable without raw HTTP codes`() {
        val unauthorized = CloudTtsException.HttpError(401, "").message.orEmpty()
        assertFalse(unauthorized, unauthorized.contains("HTTP "))
        assertTrue(unauthorized, unauthorized.contains("凭据") || unauthorized.contains("API Key"))

        val outage = CloudTtsException.HttpError(502, "").message.orEmpty()
        assertFalse(outage, outage.contains("HTTP "))
        assertTrue(outage, outage.contains("暂时不可用"))
    }
}
