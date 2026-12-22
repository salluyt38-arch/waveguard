package com.waveguard.app.skydive

import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun captureSizeKeepsPortraitLandscapeAndSquare() {
        assertEquals(540 to 1212, LocalAgent.captureSize(1080, 2426))
        assertEquals(1212 to 540, LocalAgent.captureSize(2426, 1080))
        assertEquals(540 to 540, LocalAgent.captureSize(1080, 1080))
    }
}
