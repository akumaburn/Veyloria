package com.eonmux.chatllm.comfyui;

import com.eonmux.chatllm.config.AppConfig;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

@ApplicationScoped
@Slf4j
public class PromptEnhancer {

    private final Vertx vertx;
    private final Pool mysqlPool;
    private final AppConfig config;

    @Inject
    public PromptEnhancer(Vertx vertx, Pool mysqlPool, AppConfig config) {
        this.vertx = vertx;
        this.mysqlPool = mysqlPool;
        this.config = config;
    }

    /**
     * Enhance a narrative description into an image generation prompt without
     * world-state tags.
     */
    public Uni<ImagePrompt> enhance(String narrativeContext, String characterId, String triggerType) {
        return enhance(narrativeContext, characterId, triggerType, null);
    }

    /**
     * Enhance a narrative description into an image generation prompt.
     * Appends world-state tags (weather, time of day, mood, location) from the
     * conversation's world_state row when supplied, so generated backdrops
     * match the authoritative scene.
     *
     * <p>The character's own identity (name, structured appearance,
     * description) is loaded when a characterId is supplied: without it every
     * character degrades to the same generic prompt, and ComfyUI's execution
     * cache then serves one image to all of them.
     */
    public Uni<ImagePrompt> enhance(String narrativeContext, String characterId, String triggerType, JsonObject worldState) {
        // Get character visual references if characterId is provided
        Uni<List<VisualRef>> refsUni = characterId != null
            ? getCharacterVisualRefs(characterId)
            : Uni.createFrom().item(new ArrayList<>());

        Uni<CharacterProfile> profileUni = characterId != null
            ? getCharacterProfile(characterId)
            : Uni.createFrom().item((CharacterProfile) null);

        return refsUni.chain(refs -> profileUni.map(profile -> {
            StringBuilder positive = new StringBuilder();
            StringBuilder negative = new StringBuilder();

            // Add trigger-type-specific quality tags
            switch (triggerType != null ? triggerType : "scene_change") {
                case "scene_change":
                    positive.append("photorealistic landscape, natural environment, atmospheric lighting, ");
                    break;
                case "character_portrait":
                    positive.append("photorealistic portrait, realistic skin texture, natural facial features, ");
                    break;
                case "action_shot":
                    positive.append("dynamic action scene, cinematic motion blur, dramatic natural lighting, ");
                    break;
                case "item":
                    positive.append("highly detailed object, close-up product photography, studio lighting, ");
                    break;
                case "map":
                    positive.append("top-down map view, fantasy cartography, detailed, ");
                    break;
            }

            // Character identity: the subject must be distinct per character or
            // the diffusion cache (and the model) will blend them together.
            if (profile != null) {
                String identity = identityFragment(profile);
                if (!identity.isEmpty()) positive.append(identity).append(", ");
            }

            // Add authoritative world-state tags so the backdrop matches the scene.
            if (worldState != null) {
                List<String> tags = new ArrayList<>();
                for (String key : new String[]{"weather", "timeOfDay", "mood", "currentLocation"}) {
                    String value = worldState.getString(key);
                    if (value != null && !value.isBlank()) tags.add(value.trim());
                }
                if (!tags.isEmpty()) positive.append(String.join(", ", tags)).append(", ");
            }

            // Add narrative context as main prompt
            positive.append(narrativeToPrompt(narrativeContext));

            // Add character visual references
            for (VisualRef ref : refs) {
                if (ref.promptFragment != null) {
                    positive.append(", ").append(ref.promptFragment);
                }
                if (ref.negativeFragment != null) {
                    negative.append(ref.negativeFragment).append(", ");
                }
            }

            // Add quality tags. Photorealism wording on purpose: the old
            // "masterpiece, best quality" set is anime-tag language that pulled
            // the H3 model into a cartoon look.
            positive.append(", photorealistic, highly detailed, sharp focus, natural lighting");
            negative.append("low quality, blurry, deformed, disfigured, bad anatomy, watermark, text, anime, cartoon, illustration, painting, 3d render, cgi, stylized, sketch, drawing, flat color");

            return new ImagePrompt(positive.toString(), negative.toString(), refs);
        }));
    }

    /**
     * Compose the per-character identity fragment: front-loaded nationality
     * lead, name, structured appearance fields, and the (truncated)
     * description. Every non-empty field makes the prompt distinct per
     * character, which is what busts ComfyUI's execution cache between roster
     * members.
     */
    static String identityFragment(CharacterProfile p) {
        List<String> parts = new ArrayList<>();
        // The nationality lead goes first. SDXL cross-attention weights the
        // opening tokens most heavily, and on Phoenix10 (an SDXL
        // Illustrious-Real photoreal checkpoint) the identity descriptor must
        // be the first phrase for facial structure to match the character's
        // background.
        String lead = nationalityLead(p);
        if (!lead.isEmpty()) parts.add(lead);
        if (p.name != null && !p.name.isBlank()) parts.add(p.name.trim());
        // Gender and age are already folded into the lead when a nationality is
        // present; only emit them as standalone tags in the nationality-less
        // fallback.
        if (p.gender != null && !p.gender.isBlank() && lead.isEmpty()) parts.add(p.gender.trim());
        if (p.ageYears != null && lead.isEmpty()) parts.add(p.ageYears + " years old");
        if (p.hair != null && !p.hair.isBlank()) parts.add(p.hair.trim());
        if (p.eyes != null && !p.eyes.isBlank()) parts.add(p.eyes.trim());
        if (p.build != null && !p.build.isBlank()) parts.add(p.build.trim());
        String head = String.join(", ", parts);
        String desc = narrativeToPrompt(p.description);
        if (head.isEmpty()) return desc;
        return desc.isEmpty() ? head : head + ", " + desc;
    }

    /**
     * The leading identity phrase for a character with a nationality, per the
     * Phoenix10 prompting guidelines: natural-language sentence form with the
     * nationality as the first modifier after age ("a 34-year-old Japanese
     * woman"). Gender and age fold into the lead when present; the bare
     * nationality stands alone when neither is on file. No (word:1.3)
     * emphasis — SDXL parses that syntax unreliably.
     */
    static String nationalityLead(CharacterProfile p) {
        if (p.nationality == null || p.nationality.isBlank()) return "";
        String nationality = p.nationality.trim();
        String gender = (p.gender != null && !p.gender.isBlank())
            ? p.gender.trim().toLowerCase(java.util.Locale.ROOT) : null;
        if (p.ageYears != null && gender != null) {
            return "a " + p.ageYears + "-year-old " + nationality + " " + gender;
        }
        if (p.ageYears != null) {
            return "a " + p.ageYears + "-year-old " + nationality + " person";
        }
        if (gender != null) return nationality + " " + gender;
        return nationality;
    }

    /**
     * Load the character's identity fields used to make prompts distinct per
     * character. Null when the character row is absent.
     */
    private Uni<CharacterProfile> getCharacterProfile(String characterId) {
        String query = "SELECT name, description, hair, eyes, gender, ageYears, build, nationality "
            + "FROM `character` WHERE characterUUID = ?";
        return mysqlPool.preparedQuery(query)
            .execute(Tuple.of(characterId))
            .map(rows -> {
                if (rows.size() == 0) return null;
                var row = rows.iterator().next();
                CharacterProfile p = new CharacterProfile();
                p.name = row.getString("name");
                p.description = row.getString("description");
                p.hair = row.getString("hair");
                p.eyes = row.getString("eyes");
                p.gender = row.getString("gender");
                p.build = row.getString("build");
                p.ageYears = row.getInteger("ageYears");
                p.nationality = row.getString("nationality");
                return p;
            })
            .onFailure().recoverWithItem((CharacterProfile) null);
    }

    /**
     * Convert narrative text to SD-style prompt keywords.
     */
    private static String narrativeToPrompt(String narrative) {
        if (narrative == null || narrative.isEmpty()) return "";

        // Extract key descriptive elements
        String prompt = narrative
            .replaceAll("\\[IMAGE:\\s*(.+?)\\]", "$1") // Extract IMAGE tag content
            .replaceAll("[.!?]+", ",")           // Sentences to comma-separated
            .replaceAll("\\s+", " ")             // Normalize whitespace
            .replaceAll("(he|she|they|it)\\s+(is|are|was|were)\\s+", "") // Remove pronouns
            .replaceAll("(the|a|an)\\s+", "")    // Remove articles
            .trim();

        // Truncate to reasonable length
        if (prompt.length() > 300) {
            prompt = prompt.substring(0, 300);
            int lastComma = prompt.lastIndexOf(",");
            if (lastComma > 200) prompt = prompt.substring(0, lastComma);
        }

        return prompt;
    }

    /**
     * Get visual references for a character.
     */
    private Uni<List<VisualRef>> getCharacterVisualRefs(String characterId) {
        String query = "SELECT * FROM character_visual_ref WHERE characterId = ? AND isActive = TRUE ORDER BY weight DESC";
        return mysqlPool.preparedQuery(query)
            .execute(Tuple.of(characterId))
            .map(rows -> {
                List<VisualRef> refs = new ArrayList<>();
                for (var row : rows) {
                    VisualRef ref = new VisualRef();
                    ref.referenceType = row.getString("referenceType");
                    ref.referencePath = row.getString("referencePath");
                    ref.promptFragment = row.getString("promptFragment");
                    ref.negativeFragment = row.getString("negativeFragment");
                    ref.weight = row.getDouble("weight");
                    refs.add(ref);
                }
                return refs;
            })
            .onFailure().recoverWithItem(new ArrayList<>());
    }

    public static class ImagePrompt {
        public final String positive;
        public final String negative;
        public final List<VisualRef> references;

        public ImagePrompt(String positive, String negative, List<VisualRef> references) {
            this.positive = positive;
            this.negative = negative;
            this.references = references;
        }
    }

    public static class VisualRef {
        public String referenceType;
        public String referencePath;
        public String promptFragment;
        public String negativeFragment;
        public Double weight;
    }

    /** Character identity fields used to build a distinct prompt per character. */
    public static class CharacterProfile {
        public String name;
        public String description;
        public String hair;
        public String eyes;
        public String gender;
        public String build;
        public Integer ageYears;
        public String nationality;
    }
}
