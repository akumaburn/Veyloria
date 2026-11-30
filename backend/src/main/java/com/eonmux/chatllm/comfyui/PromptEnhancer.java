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
     * <p>A {@code character_portrait} ignores the narrative and the world
     * state: a portrait is the character's identity image, so every render of
     * it (first portrait, regeneration from the character page or from a
     * story) must be framed and described the same way. See
     * {@link #portraitPrompt}.
     *
     * <p>Image references contribute pixels to reference-conditioned graphs,
     * never words: their {@code promptFragment} is a panel label (front,
     * back, leg_foot) that would pull the framing in every direction. Only
     * text references add prompt fragments.
     */
    public Uni<ImagePrompt> enhance(String narrativeContext, String characterId, String triggerType, JsonObject worldState) {
        Uni<List<VisualRef>> refsUni = characterId != null
            ? getCharacterVisualRefs(characterId)
            : Uni.createFrom().item(new ArrayList<>());

        Uni<CharacterProfile> profileUni = characterId != null
            ? getCharacterProfile(characterId)
            : Uni.createFrom().item((CharacterProfile) null);

        String trigger = triggerType != null ? triggerType : "scene_change";
        return refsUni.chain(refs -> profileUni.map(profile -> {
            List<VisualRef> textRefs = refs.stream().filter(PromptEnhancer::isTextReference).toList();
            if (PORTRAIT_TRIGGER.equals(trigger)) {
                return new ImagePrompt(portraitPrompt(profile, fragments(textRefs, true)),
                    portraitNegative(profile, fragments(textRefs, false)),
                    refs, subjectDescription(profile));
            }

            List<String> parts = new ArrayList<>();
            String lead = TRIGGER_LEADS.get(trigger);
            if (lead != null) parts.add(lead);
            parts.add(QUALITY_SUFFIX);
            if (profile != null) parts.add(identityFragment(profile));
            if (worldState != null) {
                for (String key : new String[]{"weather", "timeOfDay", "mood", "currentLocation"}) {
                    parts.add(worldState.getString(key));
                }
            }
            parts.add(narrativeToPrompt(narrativeContext));
            parts.add(fragments(textRefs, true));
            return new ImagePrompt(joinTags(parts.toArray(String[]::new)),
                joinTags(fragments(textRefs, false), BASE_NEGATIVE),
                refs, subjectDescription(profile));
        }));
    }

    static final String PORTRAIT_TRIGGER = "character_portrait";

    /**
     * The fixed shot every portrait uses. It sits right after the subject so
     * SDXL reads the composition from the first CLIP chunk, and it names one
     * framing only: conflicting shot words (full body, back view) are what
     * make regenerations wander.
     */
    static final String PORTRAIT_FRAMING =
        "head and shoulders portrait, facing the camera, looking at the viewer, centered composition";
    static final String PORTRAIT_SETTING =
        "plain softly blurred neutral background, soft even studio lighting";
    /**
     * Quality tags tuned for the Illustrious-family checkpoints: their own
     * aesthetic tags carry the render, with "semi-realistic, detailed skin"
     * steering toward the grounded look portraits want. "Photorealistic" and
     * "realistic skin texture" fought the base weights and were dropped, and
     * the negative no longer punishes "anime/illustration" — for an
     * Illustrious model that only degrades it.
     */
    static final String QUALITY_SUFFIX =
        "masterpiece, best quality, amazing quality, very aesthetic, absurdres, "
            + "semi-realistic, detailed skin, highly detailed, sharp focus";
    static final String BASE_NEGATIVE =
        "low quality, worst quality, blurry, deformed, disfigured, bad anatomy, "
            + "watermark, text, jpeg artifacts, signature, flat color";
    /** Shot faults a head-and-shoulders portrait must avoid, ahead of the shared quality negatives. */
    static final String PORTRAIT_NEGATIVE =
        "full body, wide shot, cropped head, out of frame, multiple people, extra limbs, back view, "
            + "busy background, " + BASE_NEGATIVE;

    /**
     * The portrait negative: first the cues that rule out the opposite gender
     * presentation and age, then the shot faults and quality negatives.
     */
    static String portraitNegative(CharacterProfile profile, String extraFragments) {
        String presentation = profile == null ? ""
            : SubjectPresentation.negative(presentation(profile), SubjectPresentation.stage(profile.ageYears));
        return joinTags(presentation, PORTRAIT_NEGATIVE, extraFragments);
    }

    private static final java.util.Map<String, String> TRIGGER_LEADS = java.util.Map.of(
        "scene_change", "photorealistic landscape, natural environment, atmospheric lighting",
        "action_shot", "dynamic action scene, cinematic motion blur, dramatic natural lighting",
        "item", "highly detailed object, close-up product photography, studio lighting",
        "map", "top-down map view, fantasy cartography, detailed");

    /** Longest visual description a portrait carries, so the subject and shot stay in front. */
    static final int PORTRAIT_DETAIL_CHARS = 220;

    /**
     * The SDXL prompt, ordered by declining token weight: quality tags lead
     * (the checkpoint's style anchors only hold when they open the prompt),
     * then the subject with its gender/age cues directly beside it (the
     * anti-drift anchor must not sit behind framing boilerplate), the fixed
     * framing, physical traits, clothing and gear, reference fragments, and
     * the setting last. Names, personality and backstory are left out: SDXL
     * has no concept of an invented name, and abstract traits only add noise.
     */
    static String portraitPrompt(CharacterProfile profile, String extraFragments) {
        List<String> parts = new ArrayList<>();
        parts.add(QUALITY_SUFFIX);
        parts.add(subjectLead(profile));
        parts.add(presentationCues(profile));
        parts.add(PORTRAIT_FRAMING);
        if (profile != null) {
            parts.add(physicalTraits(profile));
            parts.add(visualDetail(profile));
        }
        parts.add(extraFragments);
        parts.add(PORTRAIT_SETTING);
        return joinTags(parts.toArray(String[]::new));
    }

    /**
     * Who is pictured, without any shot or quality words: the subject lead,
     * traits, and clothing. Reference-conditioned graphs append this to their
     * own framing text, which must not be contradicted.
     */
    static String subjectDescription(CharacterProfile profile) {
        if (profile == null) return "";
        return joinTags(subjectLead(profile), presentationCues(profile), physicalTraits(profile),
            visualDetail(profile));
    }

    /** "an 18-year-old young man", "a person" when nothing is known. */
    static String subjectLead(CharacterProfile p) {
        if (p == null) return "a person";
        String lead = nationalityLead(p);
        if (!lead.isEmpty()) return lead;
        SubjectPresentation.Gender gender = presentation(p);
        SubjectPresentation.Stage stage = SubjectPresentation.stage(p.ageYears);
        if (gender == SubjectPresentation.Gender.UNSPECIFIED && stage == SubjectPresentation.Stage.UNKNOWN) {
            return "a person";
        }
        return SubjectPresentation.lead(gender, stage, p.ageYears, p.gender);
    }

    /** Short male/female and age cues repeating the subject; empty without a presentation. */
    static String presentationCues(CharacterProfile p) {
        if (p == null) return "";
        return SubjectPresentation.cues(presentation(p), SubjectPresentation.stage(p.ageYears));
    }

    private static SubjectPresentation.Gender presentation(CharacterProfile p) {
        return SubjectPresentation.gender(p.gender, p.pronouns);
    }

    /**
     * "an 18-year-old", "a 34-year-old": the article follows the first spoken
     * word of the number. "eight..." is "an" at any magnitude (8, 80, 800,
     * 8000); "eleven" and "eighteen" are "an" as two-digit years and as the
     * start of the thousands (11000, 18000) — but "a 1100" ("one thousand…")
     * and "a 110000" ("one hundred ten thousand…").
     */
    static String aged(int years) {
        String digits = Integer.toString(years);
        boolean vowelSound = digits.startsWith("8")
            || digits.equals("11") || digits.equals("18")
            || (digits.length() == 5 && (digits.startsWith("11") || digits.startsWith("18")));
        return (vowelSound ? "an " : "a ") + digits + "-year-old";
    }

    /** Hair, eyes and build, each with its noun so "Grey" reads as grey eyes. */
    static String physicalTraits(CharacterProfile p) {
        return joinTags(withNoun(p.hair, "hair", "hair"), withNoun(p.eyes, "eye", "eyes"),
            withNoun(p.build, "build", "build"));
    }

    /** The character's appearance (clothing, gear, marks), or the description when none is written. */
    static String visualDetail(CharacterProfile p) {
        String source = p.appearance != null && !p.appearance.isBlank() ? p.appearance : p.description;
        return truncateAtComma(narrativeToPrompt(source), PORTRAIT_DETAIL_CHARS);
    }

    /** "Ash-blonde, often messy" becomes "ash-blonde hair, often messy"; text naming the noun is kept. */
    static String withNoun(String value, String marker, String noun) {
        if (value == null || value.isBlank()) return "";
        String text = value.strip().replaceAll("[.]+$", "");
        if (text.isEmpty()) return "";
        text = Character.toLowerCase(text.charAt(0)) + text.substring(1);
        if (text.toLowerCase(java.util.Locale.ROOT).contains(marker)) return text;
        int comma = text.indexOf(',');
        return comma < 0 ? text + " " + noun : text.substring(0, comma) + " " + noun + text.substring(comma);
    }

    private static boolean isTextReference(VisualRef ref) {
        return ref.referenceType == null || !"image".equalsIgnoreCase(ref.referenceType);
    }

    private static String fragments(List<VisualRef> refs, boolean positive) {
        return joinTags(refs.stream()
            .map(ref -> positive ? ref.promptFragment : ref.negativeFragment)
            .toArray(String[]::new));
    }

    /** Joins non-blank tags with ", ", dropping empty pieces and stray separators. */
    static String joinTags(String... tags) {
        List<String> kept = new ArrayList<>();
        for (String tag : tags) {
            if (tag == null) continue;
            String clean = tag.strip().replaceAll("^[,\\s]+|[,\\s]+$", "").replaceAll("\\s*,(\\s*,)+", ",");
            if (!clean.isEmpty()) kept.add(clean);
        }
        return String.join(", ", kept);
    }

    /**
     * Compose the per-character identity fragment for scene and action
     * images: the subject lead, physical traits, and the (truncated) visual
     * description. Names are left out: SDXL has no concept of an invented
     * name, and every job already gets its own random seed, so identical
     * prompts never share a cached image.
     */
    static String identityFragment(CharacterProfile p) {
        return joinTags(subjectLead(p), presentationCues(p), physicalTraits(p), visualDetail(p));
    }

    /**
     * The leading identity phrase for a character with a nationality, per the
     * Phoenix10 prompting guidelines: natural-language sentence form with the
     * nationality as the first modifier after age ("a 34-year-old Japanese
     * woman"). SDXL cross-attention weights the opening tokens most heavily, so
     * this phrase opens every character prompt. No (word:1.3) emphasis: SDXL
     * parses that syntax unreliably.
     */
    static String nationalityLead(CharacterProfile p) {
        if (p.nationality == null || p.nationality.isBlank()) return "";
        // Parentheses are attention-emphasis syntax to prompt parsers, and the
        // lore clarifier inside them ("Elvish (Silvermoon)") means nothing to
        // the model; keep the leading label only.
        String nationality = p.nationality.replaceAll("\\([^)]*\\)", "").strip();
        SubjectPresentation.Gender gender = presentation(p);
        SubjectPresentation.Stage stage = SubjectPresentation.stage(p.ageYears);
        // Age adjectives precede the nationality in English: "an elderly
        // Japanese man", not "a Japanese elderly man".
        String adjective = SubjectPresentation.ageAdjective(gender, stage);
        String phrase = adjective.isEmpty()
            ? nationality + " " + SubjectPresentation.noun(gender, stage, p.gender)
            : adjective + " " + nationality + " " + SubjectPresentation.personNoun(gender, stage);
        if (adjective.isEmpty() && p.ageYears != null && p.ageYears >= 0) {
            return aged(p.ageYears) + " " + phrase;
        }
        return SubjectPresentation.withArticle(phrase);
    }

    /**
     * Load the character's identity fields used to make prompts distinct per
     * character. Null when the character row is absent.
     */
    private Uni<CharacterProfile> getCharacterProfile(String characterId) {
        String query = "SELECT name, description, appearance, hair, eyes, gender, pronouns, ageYears, build, nationality "
            + "FROM `character` WHERE characterUUID = ?";
        return mysqlPool.preparedQuery(query)
            .execute(Tuple.of(characterId))
            .map(rows -> {
                if (rows.size() == 0) return null;
                var row = rows.iterator().next();
                CharacterProfile p = new CharacterProfile();
                p.name = row.getString("name");
                p.description = row.getString("description");
                p.appearance = row.getString("appearance");
                p.hair = row.getString("hair");
                p.eyes = row.getString("eyes");
                p.gender = row.getString("gender");
                p.pronouns = row.getString("pronouns");
                p.build = row.getString("build");
                p.ageYears = row.getInteger("ageYears");
                p.nationality = row.getString("nationality");
                return p;
            })
            .onFailure().recoverWithItem((CharacterProfile) null);
    }

    /**
     * Convert narrative text to comma-separated prompt phrases. Pronoun-verb
     * pairs and articles are dropped only as whole words, so names and words
     * that merely end in "a" or "an" survive ("Elara is" stays readable).
     */
    /** Clause openers that are prose grammar, not proper nouns, and read better lowercase. */
    private static final java.util.Set<String> LOWERCASE_OPENERS = java.util.Set.of(
        "wears", "his", "her", "their", "its", "he", "she", "they", "carries", "has",
        "always", "often", "usually", "sometimes", "when", "while", "during", "with");

    static String narrativeToPrompt(String narrative) {
        if (narrative == null || narrative.isBlank()) return "";
        String prompt = narrative
            .replaceAll("\\[IMAGE:\\s*(.+?)\\]", "$1")
            .replaceAll("[.!?;]+", ",")
            .replaceAll("\\s+", " ")
            .replaceAll("(?i)\\b(he|she|they|it)\\s+(is|are|was|were)\\b\\s*", "")
            .replaceAll("(?i)\\b(the|a|an)\\s+", "")
            .replaceAll("\\s*,(\\s*,)*\\s*", ", ")
            .replaceAll("^[,\\s]+|[,\\s]+$", "")
            .trim();
        // Appearance text arrives as sentences; clause-initial grammar words
        // ("Wears standard robes", "His posture is perfect") tokenize as prose
        // while the rest of the prompt is lowercase tags.
        String[] clauses = prompt.split(", ");
        for (int i = 0; i < clauses.length; i++) {
            String clause = clauses[i];
            int space = clause.indexOf(' ');
            String first = space < 0 ? clause : clause.substring(0, space);
            if (LOWERCASE_OPENERS.contains(first.toLowerCase(java.util.Locale.ROOT))) {
                clauses[i] = Character.toLowerCase(first.charAt(0)) + first.substring(1)
                    + (space < 0 ? "" : clause.substring(space));
            }
        }
        return truncateAtComma(String.join(", ", java.util.List.of(clauses)), 300);
    }

    /** Cuts text to at most {@code max} characters, preferring the last phrase boundary. */
    static String truncateAtComma(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        String cut = text.substring(0, max);
        int lastComma = cut.lastIndexOf(',');
        if (lastComma > max * 2 / 3) return cut.substring(0, lastComma).trim();
        int lastSpace = cut.lastIndexOf(' ');
        return (lastSpace > 0 ? cut.substring(0, lastSpace) : cut).trim();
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
        /** Who is pictured, without shot or quality words; empty without a character. */
        public final String subject;

        public ImagePrompt(String positive, String negative, List<VisualRef> references, String subject) {
            this.positive = positive;
            this.negative = negative;
            this.references = references;
            this.subject = subject == null ? "" : subject;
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
        public String appearance;
        public String hair;
        public String eyes;
        public String gender;
        public String pronouns;
        public String build;
        public Integer ageYears;
        public String nationality;
    }
}
