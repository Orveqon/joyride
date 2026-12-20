package inc.`fun`.joyride.provider

import inc.`fun`.joyride.provider.gemini.GeminiBidiProtocol
import inc.`fun`.joyride.provider.openai.OpenAIRealtimeProtocol
import org.junit.Assert.*
import org.junit.Test

class ProtocolBuildersTest {
    @Test fun bidiSetupUsesUppercaseSchemasAndAudioTranscription() {
        val config = ProviderConfig(provider = "gemini", model = ProviderConfig.GEMINI_WS_MODEL, apiKey = "k")
        val body = GeminiBidiProtocol.setupBody(config, "prompt", Tools.declarations())
        val setup = body.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup.getString("model"))
        val generation = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", generation.getJSONArray("responseModalities").getString(0))
        assertEquals("Fola", generation.getJSONObject("speechConfig").getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        assertEquals("prompt", setup.getJSONObject("systemInstruction").getJSONArray("parts")
            .getJSONObject(0).getString("text"))
        val declarations = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(Tools.NAMES.size, declarations.length())
        val tap = declarations.getJSONObject(0)
        assertEquals("tap", tap.getString("name"))
        val parameters = tap.getJSONObject("parameters")
        assertEquals("OBJECT", parameters.getString("type"))
        assertEquals("NUMBER", parameters.getJSONObject("properties").getJSONObject("x").getString("type"))
        assertTrue(setup.has("outputAudioTranscription"))
    }

    @Test fun qwenSessionUpdateUsesNestedFunctionToolsAndVideoCompaction() {
        val config = ProviderConfig(provider = "qwen", model = ProviderConfig.QWEN_OMNI_MODEL, apiKey = "k")
        val body = OpenAIRealtimeProtocol.sessionUpdate(config, "prompt", Tools.declarations())
        assertEquals("session.update", body.getString("type"))
        val session = body.getJSONObject("session")
        assertEquals("prompt", session.getString("instructions"))
        assertEquals("normal", session.getJSONObject("video").getJSONObject("input")
            .getString("representation_compact"))
        val tool = session.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", tool.getString("type"))
        assertTrue(tool.getJSONObject("function").has("parameters"))
        assertFalse(tool.has("name"))
        assertTrue(OpenAIRealtimeProtocol.url(config).startsWith(
            "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime"
        ))
    }

    @Test fun openRouterUsesFlatToolsAndPcm16AndSkipsVideoWhenVisionOff() {
        val config = ProviderConfig(
            provider = "openrouter",
            model = "example/realtime-model",
            apiKey = "k",
            vision = false,
        )
        val body = OpenAIRealtimeProtocol.sessionUpdate(config, "prompt", Tools.declarations())
        val session = body.getJSONObject("session")
        assertEquals("pcm16", session.getString("input_audio_format"))
        assertFalse(session.has("video"))
        val tool = session.getJSONArray("tools").getJSONObject(0)
        assertTrue(tool.has("name"))
        assertFalse(tool.has("function"))
        assertTrue(OpenAIRealtimeProtocol.url(config).startsWith(
            "wss://openrouter.ai/api/alpha/realtime?model=example%2Frealtime-model"
        ))
    }
}
