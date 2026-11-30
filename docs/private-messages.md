# Private messages

In a group chat or roleplay, a player can talk with one character without the rest of the group knowing, and a character can take the player aside on its own. Each character knows only what it was present for in the group and what was said to it privately.

## Using it

The lock-and-bubble button in the group header opens **Private messages**. It is visible at every width and shows a count of threads with unread replies.

- The panel lists the characters **Here now** first, then **Earlier** threads with characters who have since left the scene. A row shows the last line, an unread dot, or *writing…* while a reply streams.
- Opening a row shows the thread. Its header reads *Only you and {name} see this*, and the composer, which supports voice input, sends a whisper to that character.
- A character's card in a group scene has a **Message privately** button that opens the thread directly.
- When a private reply arrives while its thread is closed, a toast offers to open it.
- Characters who are offstage or inactive cannot be messaged. Their existing threads stay readable.

From `md` up the panel sits beside the transcript in the space the roleplay tools use; opening one closes the other. On phones the panel takes over the transcript, brings its own composer, and the group composer is hidden until the panel closes. Private messages never appear in the group transcript.

## What each party knows

Every message is either **shared** or **private**.

| Message | Columns | Visible to |
| --- | --- | --- |
| Shared group line | `privateCharacterId IS NULL`; `audience` holds the ids of the characters present when it was saved | Every player; each character listed in `audience` |
| Private line | `privateCharacterId` and `privateUserId` | That player and that character |

`audience` is a snapshot of the present cast (`isActive = TRUE` and `isIntroduced` not `FALSE`), taken by every shared insert. A NULL audience means everyone. That covers rows saved before this feature and openings with no cast yet.

A character's prompt history (`LLMBridge.getCharacterHistory`) is its private threads, its own lines, and the shared lines it was present for. A character who joins later does not know what was said before it arrived. Narration, the agent pipeline, turn-taking, knowledge extraction, search and the group timeline use shared lines only. Players see shared lines plus their own threads, including in search and data export. The SQL rules live in `MessageVisibility`.

Each private line is labelled with who it was between. In a group turn, private lines reach the model as labelled context (`[Amir, privately to you]`, `[You, privately to Amir]`), never as a player turn or one of the character's own group turns, together with a rule not to reveal them unless the character chooses to. In a private turn with Amir, only Amir's conversation is presented as the current exchange; the character's private conversations with other players stay labelled as theirs. The model never answers another player's whisper in Amir's thread, and is told to keep those conversations from Amir.

## Private replies

`sendPrivateMessage` shares the per-user message rate limit, checks the caller's access and that the character is present, saves the line, and sends `private.character.respond`. The reply waits in the same global LLM queue as group turns. When it starts, it checks again that the character is still present and the player still has access, and otherwise tells the player why it cannot answer. It then:

- uses the character's full system prompt, its affinity and alignment toward the player, its surroundings and inventory, and a **PRIVATE CONVERSATION** block. The block tells it this is not a group turn, to speak only to the player, and to keep it to one short paragraph;
- streams only to `conversation:{id}:private:{userId}:message-stream` (the `privateMessageStream` subscription). It skips the group stream buffer, typing indicator and turn state;
- is saved to the thread, and only then is its completion frame published, with the saved text. A client that reloads the thread on completion therefore always finds the reply.

Several whispers sent before the reply starts are answered by one reply that reads them all. Stopping, pausing or rewinding the group never cancels a private reply.

## Characters starting a conversation

When a group round settles and the player's turn reopens, `PrivateInitiativeService` considers a private opening:

- only with at least two present characters;
- only once the cooldown has passed: the number of shared player messages since the last character-started conversation must reach `chatllm.private-messages.initiative-cooldown-rounds`.

The decision reads only recent group lines that every present character witnessed, so the reason handed to the chosen character cannot carry anything it did not see. The `ConfidantAgent` makes one strict judgment ([atomic decisions](DEVELOPER_GUIDE.md#atomic-llm-decisions)). It returns either `{"whisper":false}` or `{"whisper":true,"characterId":"…","reason":"…"}`, and the character it names must be present. The chosen character then writes its opening through the private reply path, addressed to the player who last spoke to the group. The opening is marked `agentMetadata.privateOpening`. Only one opening per conversation can be pending at a time, and an opening that cannot run is dropped quietly.

| Property | Environment variable | Default |
| --- | --- | --- |
| `chatllm.private-messages.character-initiative` | `PRIVATE_MESSAGES_CHARACTER_INITIATIVE` | `true` |
| `chatllm.private-messages.initiative-cooldown-rounds` | `PRIVATE_MESSAGES_INITIATIVE_COOLDOWN_ROUNDS` | `4` |

## History changes

Private messages cannot be edited, regenerated or deleted. Editing or regenerating a group message rewinds the shared timeline only; private threads are kept. Only shared replies from other players lock an edit.

A data export includes the exporting player's own private messages. Import skips them and reports how many were skipped: import does not restore group structure, and a private line must never become a shared one.

## API

```graphql
mutation { sendPrivateMessage(input: { conversationId: "…", characterId: "…", content: "Meet me outside." }) { id seq } }
query { privateThreads(conversationId: "…") { characterId messageCount lastSeq lastMessage { content role } } }
query { privateMessages(conversationId: "…", characterId: "…", limit: 30, before: "123") { items { id seq role content } hasMore cursor } }
subscription { privateMessageStream(conversationId: "…") { id content streamingContent isComplete error privateCharacterId } }
```

`privateMessages` pages from newest to oldest; `cursor` is the `seq` to pass as `before` for the next page. Unread state is kept per browser, in the persisted `privateMessageStore`, as the highest seq seen per thread.
