package com.waveguard.app.skydive

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LocalAgentTest {
    @Test fun normalizesCommonHindiVoiceCommands() {
        val normalized = LocalAgent.normalizeHindi("व्हाट्सएप खोलो और नीचे स्क्रॉल करो")
        assertEquals("whatsapp open aur neeche scroll karo", normalized)
    }

    @Test fun tryInstantHandlesNavigationAndMathWithoutHijackingCompoundTasks() {
        val dummyContext = ContextWrapper(null)

        val back = LocalAgent.tryInstant(dummyContext, "peeche jao", 1080, 2400)
        assertNotNull(back)
        assertEquals("key", back!!.getJSONObject(0).getString("name"))
        assertEquals("back", back.getJSONObject(0).getString("key"))
        assertEquals("done", back.getJSONObject(1).getString("name"))

        val math = LocalAgent.tryInstant(dummyContext, "12 + 30", 1080, 2400)
        assertNotNull(math)
        assertEquals("done", math!!.getJSONObject(0).getString("name"))
        assertEquals("Answer is 42", math.getJSONObject(0).getString("text"))

        assertEquals("3.75", LocalAgent.evalMath("15 / 4"))
        assertNull(LocalAgent.evalMath("10 / 0"))

        assertNull(LocalAgent.tryInstant(dummyContext, "open whatsapp and send hi to papa", 1080, 2400))
    }
}
