package com.eonmux.chatllm.llm;

import com.eonmux.chatllm.models.Settings;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LLMParameterBuilderTest {

    private static final JsonObject NO_CONFIG = new JsonObject();

    private static void assertSampling(JsonObject params, double temperature, double topP, int topK) {
        assertEquals(temperature, params.getDouble("temperature"));
        assertEquals(topP, params.getDouble("top_p"));
        assertEquals(topK, params.getInteger("top_k"));
    }

    @Test void builtInDefaultsAreTemperatureOneTopPPointNineTopKForty() {
        assertSampling(LLMParameterBuilder.buildParameters(null, "hi", NO_CONFIG), 1.0, 0.9, 40);
        assertSampling(LLMParameterBuilder.buildOpenAIParameters(null, new JsonArray(), "m", NO_CONFIG), 1.0, 0.9, 40);
    }

    @Test void serverConfigComesBeforeBuiltInDefaults() {
        JsonObject config = new JsonObject().put("temperature", 0.8).put("topP", 0.95).put("topK", 20);
        assertSampling(LLMParameterBuilder.buildParameters(null, "hi", config), 0.8, 0.95, 20);
        assertSampling(LLMParameterBuilder.buildOpenAIParameters(null, new JsonArray(), "m", config), 0.8, 0.95, 20);
    }

    @Test void theUsersSettingsComeFirst() {
        Settings.LLMSettings settings = new Settings.LLMSettings();
        settings.setTemperature(0.5);
        settings.setTopP(0.8);
        settings.setTopK(10);
        JsonObject config = new JsonObject().put("temperature", 1.0).put("topP", 0.9).put("topK", 40);
        assertSampling(LLMParameterBuilder.buildParameters(settings, "hi", config), 0.5, 0.8, 10);
        assertSampling(LLMParameterBuilder.buildOpenAIParameters(settings, new JsonArray(), "m", config), 0.5, 0.8, 10);
    }

    @Test void newUserSettingsStartAtTheDefaults() {
        Settings.LLMSettings settings = new Settings.LLMSettings();
        assertEquals(1.0, settings.getTemperature());
        assertEquals(0.9, settings.getTopP());
        assertEquals(40, settings.getTopK());
    }
}
