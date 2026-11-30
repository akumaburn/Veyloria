/**
 * Pure helpers for private conversations inside group chats and roleplays.
 */

import type { ConversationCharacter, PrivateMessage, StreamingMessage } from '@/graphql/types';

/** A character's private reply while it streams. */
export interface PrivateDraft {
  messageId: string;
  characterId: string;
  displayName?: string | null;
  content: string;
  isComplete: boolean;
  error?: string | null;
}

export type PrivateDrafts = Readonly<Record<string, PrivateDraft>>;

const THINKING_BLOCK = /<think(?:ing)?>[\s\S]*?<\/think(?:ing)?>/gi;
const OPEN_THINKING_BLOCK = /<think(?:ing)?>[\s\S]*$/i;

/** Key of one private thread: one conversation, one character. */
export function threadKey(conversationId: string, characterId: string): string {
  return `${conversationId}:${characterId}`;
}

/** A character can be messaged privately while it is active and on stage. */
export function isPresent(member: Pick<ConversationCharacter, 'isActive' | 'isIntroduced'>): boolean {
  return member.isActive && member.isIntroduced !== false;
}

export function isFromPlayer(message: Pick<PrivateMessage, 'role'>): boolean {
  return message.role.toLowerCase() === 'user';
}

export function seqOf(value: number | string | null | undefined): number {
  const seq = Number(value);
  return Number.isFinite(seq) ? seq : 0;
}

/** The reply without any reasoning the model streamed before it. */
export function visibleReply(text: string): string {
  return text.replace(THINKING_BLOCK, '').replace(OPEN_THINKING_BLOCK, '').trim();
}

/** A one-line preview of a message for the thread list. */
export function previewText(text: string, max = 90): string {
  const flat = visibleReply(text).replace(/[*_`#>]/g, '').replace(/\s+/g, ' ').trim();
  return flat.length <= max ? flat : `${flat.slice(0, max - 1).trimEnd()}…`;
}

/**
 * Fold one stream frame into the drafts, keyed by character. A frame either
 * carries the full text so far (streamingContent) or a delta (content). A
 * sync shorter than what is already shown is a late frame and is ignored.
 */
export function applyPrivateFrame(drafts: PrivateDrafts, frame: StreamingMessage): PrivateDrafts {
  const characterId = frame.privateCharacterId ?? frame.characterId;
  if (!characterId || !frame.id) return drafts;
  const current = drafts[characterId];
  const sameMessage = current?.messageId === frame.id;
  if (sameMessage && current.isComplete && !frame.isComplete) return drafts;
  const previous = sameMessage ? current.content : '';
  let content = previous;
  if (frame.streamingContent) {
    content = frame.streamingContent.length >= previous.length ? frame.streamingContent : previous;
  } else if (frame.content) {
    content = previous + frame.content;
  }
  return {
    ...drafts,
    [characterId]: {
      messageId: frame.id,
      characterId,
      displayName: frame.displayName ?? current?.displayName,
      content,
      isComplete: frame.isComplete,
      error: frame.error ?? null,
    },
  };
}

/** Drafts without the given character's. */
export function withoutDraft(drafts: PrivateDrafts, characterId: string): PrivateDrafts {
  if (!(characterId in drafts)) return drafts;
  const next = { ...drafts };
  delete next[characterId];
  return next;
}

/** Whether a thread has a message from the character the viewer has not opened yet. */
export function isUnread(lastSeq: number, lastSeen: number | undefined, lastFromPlayer: boolean): boolean {
  return !lastFromPlayer && lastSeq > (lastSeen ?? 0);
}
