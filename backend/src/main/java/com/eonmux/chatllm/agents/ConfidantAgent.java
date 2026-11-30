package com.eonmux.chatllm.agents;

import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.services.AgentModelConfigService;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;

/**
 * Decides, after a completed group round, whether one present character
 * would now take the player aside to speak privately, and why. It only
 * chooses; the character writes its own private message afterwards.
 *
 * <p>A judgment under {@link JudgmentProtocol}: exactly
 * {@code {"whisper":false}} or
 * {@code {"whisper":true,"characterId":"…","reason":"…"}} naming a present
 * character. Anything else is retried once and then fails.
 */
public class ConfidantAgent extends BaseAgent {

    static final String SYSTEM_PROMPT = """
            Decide ONLY whether one character present in this group scene would now take the player aside to speak \
            privately.
            A private word needs a concrete, in-character reason that the scene and the character's description \
            support, and that the character would not say in front of the others: a warning about someone present, \
            a secret they hold, a confession, a private offer or request, a suspicion, or concern they would not \
            show openly.
            Most rounds need no private word. Do not invent secrets, plot twists, or knowledge the character could \
            not have. Never pick a character to repeat what was said openly.
            Return ONLY JSON: {"whisper":false}
            or {"whisper":true,"characterId":"exact id from PRESENT","reason":"one short sentence: what they want to \
            tell the player privately and why"}.""";

    static final int MAX_LINE_CHARS = 400;
    static final int MAX_DESCRIPTION_CHARS = 200;

    public ConfidantAgent(Vertx vertx, Pool pool, AppConfig config, AgentModelConfigService models) {
        super("confidant", vertx, pool, config, models);
    }

    @Override
    protected Uni<AgentResult> execute(AgentContext context, String model) {
        return callJudgment(SYSTEM_PROMPT, userPrompt(context), 200, model, value -> validDecision(value, context))
            .map(response -> AgentResult.builder()
                .structuredOutput(decision(JudgmentProtocol.object(extractContent(response))))
                .build());
    }

    static String userPrompt(AgentContext context) {
        StringBuilder prompt = new StringBuilder("=== PLAYER ===\n")
            .append(context.getPlayerName() == null ? "The player" : context.getPlayerName()).append('\n');
        prompt.append("\n=== PRESENT ===\n");
        JsonObject names = context.getCharacterNames() == null ? new JsonObject() : context.getCharacterNames();
        JsonObject descriptions = context.getCharacterDescriptions() == null
            ? new JsonObject() : context.getCharacterDescriptions();
        for (String id : context.getCharacterIdsInScene()) {
            prompt.append(id).append(" | ").append(names.getString(id, PromptNames.UNNAMED));
            String description = descriptions.getString(id);
            if (description != null && !description.isBlank()) {
                prompt.append(": ").append(clip(description.strip(), MAX_DESCRIPTION_CHARS));
            }
            prompt.append('\n');
        }
        prompt.append("\n=== RECENT SCENE ===\n");
        JsonArray recent = context.getRecentMessages() == null ? new JsonArray() : context.getRecentMessages();
        for (int i = 0; i < recent.size(); i++) {
            JsonObject line = recent.getJsonObject(i);
            String speaker = line.getString("displayName");
            if (speaker == null || speaker.isBlank()) {
                speaker = "user".equals(line.getString("role")) ? "Player" : "Narrator";
            }
            prompt.append('[').append(speaker).append("]: ")
                .append(clip(line.getString("content", ""), MAX_LINE_CHARS)).append('\n');
        }
        return prompt.toString();
    }

    /** The single-result schema: no whisper, or one whisper by a present character with a reason. */
    static boolean validDecision(JsonObject value, AgentContext context) {
        if (!JudgmentProtocol.keys(value, "whisper", "characterId", "reason")
                || !(value.getValue("whisper") instanceof Boolean whisper)) return false;
        if (!whisper) return value.size() == 1;
        return JudgmentProtocol.text(value, "characterId")
            && context.getCharacterIdsInScene().contains(value.getString("characterId"))
            && JudgmentProtocol.text(value, "reason");
    }

    /** The validated decision, with the reason trimmed to prompt size. */
    static JsonObject decision(JsonObject value) {
        if (!value.getBoolean("whisper")) return new JsonObject().put("whisper", false);
        return new JsonObject().put("whisper", true).put("characterId", value.getString("characterId"))
            .put("reason", clip(value.getString("reason").strip(), MAX_DESCRIPTION_CHARS));
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max).strip() + "…";
    }
}
