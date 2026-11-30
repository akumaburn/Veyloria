# Change log

## Unreleased — development snapshot, 2026-11-22

### Automated review

- Expand the film into a chaptered product overview covering real character/roster
  generation, relationships/alignment, world generation, empires, play, continuity,
  parties, progression, publishing and export. Add a warm romantic presenter,
  embedded chapters and clock-calibrated reuse of completed capture sections.
- Fix data export rejecting the unsupported `includeSystemData` filter; remove
  its nonfunctional checkbox and test selected-section download behavior.

- Capture the adventure film at native 1920-pixel, 100% browser scale; add held
  focus zooms and a closer native 3D travel camera. Give promotional commentary
  an independent lively presenter and support live-model capture deadlines.

- Add a separate real-model adventure capture with audible narrator/character
  playback, an explored local map, actual world travel, item effects and party
  combat votes. Preserve the complete viewport with synchronized speech and
  action/result cuts; document the film script and acceptance gates.

- Refine the capability short with dark-mode captures, stable shots, purposeful
  punch-in/mode cuts, reused Ming narration and encoded-picture stability checks.

- Add a disposable full-stack review runner, Playwright browser journeys,
  accessibility/screenshots/traces, coverage-gap reports and CI evidence uploads.
- Exercise permissions, inventory effects, maps, narrator controls, ordered
  speech playback, travel/arrival/resident greetings and multiplayer combat votes.
- Add optional real-model judgment checks and fresh-reference Ming synthesis;
  render a reproducible animated capability short from actual product captures.
- Restrict unit coverage to application source so generated bundles and tooling
  do not distort the coverage baseline.
- Serialize SSE drain batches and terminal callbacks across Vert.x contexts so
  rapid upstream bursts cannot reorder/corrupt streamed or persisted replies.

### Publication snapshot

- Replace private development ancestry with one initial source commit, using a
  non-deliverable public author email. Keep recovery history outside the repo.
- Exclude every hidden directory from version control, retain standard dotfiles,
  and preserve workflow definitions as inactive templates under visible `ci/`.
- Add a tracked-path publication check and record the final secret/history scan.

### Public development readiness

- Add a dated publication/security assessment, vulnerability reporting policy,
  documentation link checks and scoped secret-scanner fixture exceptions.
- Refresh the frontend lockfile to clear reported advisories; use Vite 8,
  Vitest 4, Bun 1.4.5+ and Node.js 24 LTS. Patch Quarkus to 3.36.3 and document
  remaining Java/Ming runtime advisories without claiming production hardening.
- Fix Compose provider settings, MySQL schema-ready health checks and startup
  privileges, non-root backend log storage and private monitoring/inference ports.
- Validate fresh core installs with a disposable Compose smoke runner and CI job.
  Correct CPU demo, optional GPU/LLM, native environment and destructive SQL docs.
- Make CI work for the current branch and fork PRs without deployment secrets;
  replace unconfigured publishing/SSH/Slack jobs with validation and local artifacts.

### Repository maintenance

- Group dated reports under `docs/history/` and move prompt-template documentation
  into `docs/`; document directory ownership and maintained validation commands.
- Remove retired REST/session/WebSocket debug harnesses, old CSS migration tools
  and their generated report, unused legacy JSON configuration and task schema.
  Remove unused Logback/Playground resources and the retired custom socket protocol.
- Stop tracking personal assistant settings, frontend development overrides and
  live-tool state. Ignore local caches, backups, application data and model weights.
- Normalize file permissions so source, configuration and documentation are not
  executable; retain executable launch scripts and the Gradle wrapper.
- Run frontend CI tests once with coverage instead of entering watch mode.

### Narrative state and multiplayer rules

- Separate LLM judgments into strict single-result encounter, travel, interaction,
  memory, bookkeeping and review calls, with schema validation and bounded retry.
- Await service effects before dependent narration; preserve confirmed arrival
  and interaction blocks through prose/review failures.
- Establish staffed arrival scenes and stable local residents, then save narrator
  arrival before a separate character greeting. Residents stay at their location.
- Publish run-scoped processing status and reconnect snapshots. Unregister pipeline
  consumers on reload and cancel generation tasks as well as their SSE streams.
- Enforce inventory ownership, quantity, variant, effect and gift rules through
  transactions, with durable activity history and multiplayer invalidation.
- Resolve narrative combat with separate adjudication, prose and choices, expected
  round guards, persisted votes, atomic effects/narration, and paused journeys.

### Maps and interface

- Improve 2D map controls and selection, 3D terrain boundaries and camera/marker
  alignment, travel recovery and encounter links to the associated chat.
- Provide local 2D and global 2D/3D map scopes, a direct return to the conversation,
  visited-area fog, loading/error states and responsive layouts.
- Share narrator mode per conversation between chat and map. Hide authoring,
  state overrides, message rewriting, hidden/NPC rolls and AI internals in player
  mode; preserve normal travel, combat, inventory, public rolls and playback.
- Unify page headers, authentication surfaces and shared controls; improve theme,
  typography, responsive wrapping, accessibility and interaction states.
- Align GraphQL documents/types and settings, notification and progression shapes
  with the code-first schema.

### Speech

- Replace voice playback with Ming-3.0-tts-0.5B, with native/container startup,
  automatic model download and persistent caches.
- Design a fixed narrator voice and character voices from demographic fields and
  Personality, prefixing descriptions with `smooth voice,`. Reuse the first
  suitable generated clip as an acoustic reference for later speech.
- Route quoted dialogue and first-person inner voice to the character, including
  malformed orphan quotes around standalone action paragraphs. Spell out acronyms
  and preserve sentence phrasing while buffering unavoidable continuation splits.
- Support narrator block playback and ordered autoplay/read-through with saved
  progress, player-message skipping, one-message lookahead and cancellation.
- Add voice input to the composer through the browser's speech recognition, on
  desktop and mobile. A live preview shows the draft, settled words and words
  still being recognized; the player can discard (Esc), pause and resume, edit
  the text, or send it (Enter). Choose the language under Settings › Voice.
- Give the narrator character names instead of database ids for inventories and
  committed inventory actions, so opening narration no longer names characters
  by GUID; prompts never fall back to printing a raw id as a name.

### Hierarchies of order and power

- Every character carries a **station** (outcast, commoner, established,
  prominent, ruler), the **domain** whose hierarchy the station belongs to
  (Academy, Guild, Court…), and a **powerTier** (weak…legendary) derived from
  its attributes and role. Generation asks for all three; the GraphQL
  boundary validates the vocabularies; editable in the character form and
  shown on the card and in the group participants panel.
- The opening-cast selector penalizes groups that could not plausibly share
  a scene: multiple rulers, mixed institutional domains, a lone weak member
  among legends. A headmaster no longer opens a scene alongside a street
  outlaw unless the scenario names both.
- All agents receive station/domain/power through the shared character-facts
  line, so narration, casting and reviews reason about deference and
  capability without extra prompts.

### Portraits match the character's gender and age

- Derive gender presentation (gender field, falling back to pronouns) and life
  stage for image prompts, and render SDXL subjects as "teenage boy",
  "young man", "elderly woman" and the like instead of bare "man"/"woman".
- Repeat the presentation with short cues ("male, masculine features") and
  rule out the opposite presentation and age in the portrait negative prompt;
  checkpoints biased toward young women drew men of every age as women.

### Regenerate portraits from every editor

- The character form (library page and settings) gains a *Regenerate portrait*
  action next to the avatar, backed by the conversation-less
  `regeneratePortrait` mutation; the chat card keeps its story-scoped one.

### Character names stay distinct

- Generation knows the names already in the owner's library: single-character
  and roster prompts list them and are told not to reuse them (a title before
  a used name counts as a reuse), and a generated character that repeats one
  anyway is renamed instead of shipping as a near-duplicate.
- Within one roster, a title variant of an already-used name ("Professor Elara
  Vance" after "Elara Vance") is now treated as the duplicate it is, not a
  second character.
- A relationship pointing at a library-owned name resolves to nothing instead
  of an invalid index; the connected-cast repair still bridges the gap.

### Portrait checkpoint

- The default ComfyUI checkpoint is now `40607Illustrious_v10.safetensors`
  (was Phoenix10). Set `COMFYUI_DEFAULT_CHECKPOINT` to override; built-in
  workflow templates pick this up at run time, so no stored template changes.
- Portrait and scene prompts use Illustrious's own aesthetic tags
  ("masterpiece, best quality, … semi-realistic, detailed skin") instead of
  "photorealistic, realistic skin texture", which fought the base weights;
  the negative no longer punishes "anime/illustration".
- Order every prompt by declining token weight — quality tags lead, then the
  subject with its gender/age cues directly beside it, framing, traits,
  clothing, references, setting — and lowercase sentence-openers and drop
  parentheticals from appearance text so CLIP reads tags, not prose.
- The character form's portrait tile is larger (160px) and centered, with the
  regenerate control beneath it.

### Sampling defaults

- Default chat, roleplay, private replies and character generation to
  temperature 1.0, top-p 0.9 and top-k 40. A user's saved LLM settings still
  win, then `chatllm.llm.*`, then these built-in values.
- Send top-k to OpenAI-compatible servers, which previously never received it.
- Stop one-to-one chat from forcing temperature 0.7 and top-p 0.95 over the
  user's settings.

### Private messages

- Let players message one character privately in group chats and roleplays,
  and let characters take the player aside on their own after a settled round
  (strict single-result `ConfidantAgent` judgment, with a cooldown in player rounds).
- Record which characters were present for each shared message. A character's
  prompt now holds only what it witnessed plus its private threads; narration,
  agents, turn-taking, search and the group timeline exclude private lines.
- Stream private replies on a per-player channel, saved before completion, and
  add a header button with unread count, a side panel (full screen on phones)
  and a **Message privately** action on character cards.
- Keep private threads through group edits and regenerations, and block
  editing, regenerating, deleting and reacting across another player's thread.
- Keep each player's private conversations apart in a character's prompt, never
  let a group stop or pause cancel a private reply, recheck presence and access
  when a queued reply runs, and share the message rate limit.
- Skip private messages on import so they cannot become shared lines.

### Character portraits

- Render every character portrait at 1024×1024 with the same SDXL prompt from
  every entry point, so regenerating from a story keeps the first portrait's
  framing; portraits no longer pick up the story's weather, mood or location.
- Rebuild the portrait prompt for SDXL: subject first, one head-and-shoulders
  framing, traits with their nouns, clothing from the appearance, a neutral
  background and a single quality suffix, with a negative that rejects other
  framings. Names, backstory and reference panel labels stay out of the text.
- Cut reference crops only from H3 reference sheets, never from a single SDXL
  portrait, and apply the H3 avatar/portrait mode prompts that were never read.

### Documentation and ownership

- Reconcile setup, pipeline, schema upgrade and API guidance with the current code;
  index current guides separately from dated historical records.
- License the repository under Apache License 2.0 and set the copyright to
  **Copyright 2024-2026 Amir Farhad Eslampanah**.
