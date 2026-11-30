import { describe, expect, it } from 'vitest';
import type { StreamingMessage } from '@/graphql/types';
import {
  applyPrivateFrame,
  isPresent,
  isUnread,
  previewText,
  visibleReply,
  withoutDraft,
} from './privateMessages';

const frame = (overrides: Partial<StreamingMessage>): StreamingMessage => ({
  id: 'm1',
  content: '',
  role: 'assistant',
  createdAt: '2026-11-30T09:00:00Z',
  editCount: 0,
  isEdited: false,
  isDeleted: false,
  conversation: { id: 'c1' },
  conversationId: 'c1',
  characterId: 'elara',
  privateCharacterId: 'elara',
  isComplete: false,
  ...overrides,
});

describe('applyPrivateFrame', () => {
  it('appends deltas and replaces with longer syncs', () => {
    let drafts = applyPrivateFrame({}, frame({ content: 'Meet me ' }));
    drafts = applyPrivateFrame(drafts, frame({ content: 'by the well.' }));
    expect(drafts.elara.content).toBe('Meet me by the well.');

    drafts = applyPrivateFrame(drafts, frame({ streamingContent: 'Meet me by the' }));
    expect(drafts.elara.content).toBe('Meet me by the well.');

    drafts = applyPrivateFrame(drafts, frame({ streamingContent: 'Meet me by the well. Alone.', isComplete: true }));
    expect(drafts.elara).toMatchObject({ content: 'Meet me by the well. Alone.', isComplete: true });
  });

  it('ignores a late streaming frame after completion and starts fresh for a new message', () => {
    let drafts = applyPrivateFrame({}, frame({ streamingContent: 'Done.', isComplete: true }));
    expect(applyPrivateFrame(drafts, frame({ content: ' stale' }))).toBe(drafts);

    drafts = applyPrivateFrame(drafts, frame({ id: 'm2', content: 'Again' }));
    expect(drafts.elara).toMatchObject({ messageId: 'm2', content: 'Again', isComplete: false });
  });

  it('keeps the error of a failed reply and ignores frames without a character', () => {
    const drafts = applyPrivateFrame({}, frame({ isComplete: true, error: 'failed' }));
    expect(drafts.elara.error).toBe('failed');
    expect(applyPrivateFrame(drafts, frame({ characterId: undefined, privateCharacterId: null }))).toBe(drafts);
  });

  it('removes a draft without touching the others', () => {
    const drafts = applyPrivateFrame(applyPrivateFrame({}, frame({})), frame({ id: 'm9', privateCharacterId: 'bram' }));
    expect(Object.keys(withoutDraft(drafts, 'elara'))).toEqual(['bram']);
  });
});

describe('text helpers', () => {
  it('hides reasoning, finished or still streaming', () => {
    expect(visibleReply('<think>plan</think>Hello.')).toBe('Hello.');
    expect(visibleReply('Hello.<think>still thinking')).toBe('Hello.');
  });

  it('previews one flat line without markdown', () => {
    expect(previewText('*She leans in.*\n"Not here."')).toBe('She leans in. "Not here."');
    expect(previewText('x'.repeat(200), 10)).toBe(`${'x'.repeat(9)}…`);
  });
});

describe('presence and unread', () => {
  it('treats active characters as present unless they are offstage', () => {
    expect(isPresent({ isActive: true, isIntroduced: true })).toBe(true);
    expect(isPresent({ isActive: true, isIntroduced: null })).toBe(true);
    expect(isPresent({ isActive: true, isIntroduced: false })).toBe(false);
    expect(isPresent({ isActive: false, isIntroduced: true })).toBe(false);
  });

  it('marks a thread unread only for an unseen message from the character', () => {
    expect(isUnread(12, undefined, false)).toBe(true);
    expect(isUnread(12, 12, false)).toBe(false);
    expect(isUnread(12, 3, true)).toBe(false);
  });
});
