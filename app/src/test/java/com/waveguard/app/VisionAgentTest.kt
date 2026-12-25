package com.waveguard.app.skydive

import com.waveguard.app.VisionConfig
import com.waveguard.app.VisionConfig.Provider
import org.junit.Assert.assertEquals
import org.junit.Test

class VisionAgentTest {
    private val agent = VisionAgent(VisionConfig.Settings(Provider.LOCAL, "", "", "on-device"))

    @Test fun parsesStandardActionsObjectAndStripsThinkingAndFences() {
        val raw = "<think>planning click</think>\n```json\n{\"actions\":[{\"name\":\"click\",\"x\":500,\"y\":300},{\"name\":\"done\",\"text\":\"ok\"}]}\n```"
        val actions = agent.parseActions(raw)
        assertEquals(2, actions.length())
        assertEquals("click", actions.getJSONObject(0).getString("name"))
        assertEquals(500, actions.getJSONObject(0).getInt("x"))
        assertEquals("done", actions.getJSONObject(1).getString("name"))
    }

    @Test fun parsesBareArrayAndSingleActionObject() {
        val arr = agent.parseActions("[{\"name\":\"key\",\"key\":\"back\"}]")
        assertEquals(1, arr.length())
        assertEquals("back", arr.getJSONObject(0).getString("key"))

        val single = agent.parseActions("{\"name\":\"wait\",\"ms\":400}")
        assertEquals(1, single.length())
        assertEquals("wait", single.getJSONObject(0).getString("name"))
    }

    @Test fun malformedOutputReturnsEmptyArrayWithoutThrowing() {
        assertEquals(0, agent.parseActions("not json at all").length())
        assertEquals(0, agent.parseActions("{\"other\":123}").length())
    }
}
