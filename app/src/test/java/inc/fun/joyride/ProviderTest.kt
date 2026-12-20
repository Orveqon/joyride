package inc.`fun`.joyride.provider

import inc.`fun`.joyride.provider.gemini.GeminiInteractionsAuth
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderTest {
    @Test fun allToolsAreDeclaredAsGeminiFunctions() {
        val declarations = Tools.declarations()
        assertEquals(Tools.NAMES, declarations.map { it.getString("name") })
        assertEquals(Tools.NAMES.size, declarations.size)
        for (declaration in declarations) {
            assertEquals("function", declaration.getString("type"))
            assertEquals("object", declaration.getJSONObject("parameters").getString("type"))
            assertTrue(declaration.getString("description").isNotBlank())
        }
        val keys = declarations.first { it.getString("name") == Tools.PRESS_KEY }
            .getJSONObject("parameters").getJSONObject("properties").getJSONObject("key").getJSONArray("enum")
        assertEquals(listOf("back", "home", "recents", "enter", "backspace", "all_apps"),
            (0 until keys.length()).map { keys.getString(it) })
    }

    @Test fun providerConfigRoundTripsWithoutLosingKey() {
        val original = ProviderConfig(
            model = ProviderConfig.DUPLEX_MODEL,
            apiKey = "test-key",
            voice = "Puck",
            language = "ko-KR",
            thinkingLevel = "medium",
            voiceReply = false,
            vision = false,
        )
        val restored = ProviderConfig.fromJson(original.toJson())
        assertEquals(original, restored)
        assertFalse(restored.vision)
        assertTrue(restored.configured)
        assertFalse(original.toString().contains("test-key"))
    }

    @Test fun interactionBodyUsesEphemeralLiveInteractionsContract() {
        val config = ProviderConfig(apiKey = "k", model = "gemini-live-1", thinkingLevel = "minimal")
        val body = GeminiInteractionsAuth.interactionBody(config, "prompt", Tools.declarations())
        assertEquals("gemini-live-1", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        assertEquals("prompt", body.getString("system_instruction"))
        assertEquals(Tools.NAMES.size, body.getJSONArray("tools").length())
        val generation = body.getJSONObject("generation_config")
        assertEquals("minimal", generation.getString("thinking_level"))
        val speech = generation.getJSONArray("speech_config")
        assertEquals(1, speech.length())
        assertEquals("ko-KR", speech.getJSONObject(0).getString("language"))
    }

    @Test fun duplexModelRejectsMinimalThinking() {
        val config = ProviderConfig(apiKey = "k", model = ProviderConfig.DUPLEX_MODEL, thinkingLevel = "minimal")
        val body = GeminiInteractionsAuth.interactionBody(config, "prompt", emptyList())
        assertEquals("low", body.getJSONObject("generation_config").getString("thinking_level"))
    }

    @Test fun defaultConfigShape() {
        val json = JSONObject().put("provider", "gemini").put("model", "gemini-live-1").put("api_key", "key")
        val config = ProviderConfig.fromJson(json)
        assertEquals("Fola", config.voice)
        assertEquals("ko-KR", config.language)
        assertEquals("minimal", config.thinkingLevel)
        assertTrue(config.voiceReply)
    }
}
