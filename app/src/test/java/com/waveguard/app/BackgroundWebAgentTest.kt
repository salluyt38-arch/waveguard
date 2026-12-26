package com.waveguard.app.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundWebAgentTest {
    @Test fun decodesJsonEncodedWebViewStringsAndNulls() {
        assertNull(BackgroundWebAgent.decodeJsResult(null))
        assertNull(BackgroundWebAgent.decodeJsResult("null"))
        assertEquals("Title - Line1\nLine2", BackgroundWebAgent.decodeJsResult("\"Title - Line1\\nLine2\""))
        assertEquals("ok", BackgroundWebAgent.decodeJsResult("\"ok\""))
        assertEquals("42", BackgroundWebAgent.decodeJsResult("42"))
    }
}
