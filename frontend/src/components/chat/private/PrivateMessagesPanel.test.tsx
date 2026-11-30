import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, expect, it, vi } from 'vitest';
import type { PrivateMessaging, PrivateThreadState } from '@/hooks/usePrivateMessages';
import { usePrivateMessageStore } from '@/stores/privateMessageStore';
import { PrivateMessagesPanel } from './PrivateMessagesPanel';

const thread = vi.hoisted(() => ({
  state: null as unknown as PrivateThreadState,
}));

vi.mock('@/hooks/usePrivateMessages', () => ({
  usePrivateThread: () => thread.state,
}));

const cast = [
  { isActive: true, isIntroduced: true, character: { id: 'elara', name: 'Elara' } },
  { isActive: true, isIntroduced: true, character: { id: 'bram', name: 'Bram' } },
  { isActive: true, isIntroduced: false, character: { id: 'cass', name: 'Cass' } },
  { isActive: false, isIntroduced: true, character: { id: 'dov', name: 'Dov' } },
];

const messaging = (overrides: Partial<PrivateMessaging> = {}): PrivateMessaging => ({
  threads: [
    {
      characterId: 'bram',
      messageCount: 2,
      lastSeq: 40,
      lastMessage: { id: 'b2', seq: 40, content: '*He winks.* "Later."', role: 'ASSISTANT', createdAt: '' },
    },
    {
      characterId: 'dov',
      messageCount: 1,
      lastSeq: 12,
      lastMessage: { id: 'd1', seq: 12, content: 'Are you there?', role: 'USER', createdAt: '' },
    },
  ],
  drafts: {},
  savedReplies: {},
  unreadByCharacter: { bram: true, dov: false },
  unreadCount: 1,
  refreshThreads: vi.fn(),
  clearDraft: vi.fn(),
  ...overrides,
});

const send = vi.fn(async (content: string) => ({ id: 'new', seq: 41, content, role: 'USER', createdAt: '' }));

beforeEach(() => {
  send.mockClear();
  usePrivateMessageStore.setState({ openConversationId: 'c1', openCharacterId: null, lastSeen: {}, reachable: {} });
  thread.state = {
    messages: [
      { id: 'e1', seq: 5, content: 'Can I trust Bram?', role: 'USER', createdAt: '' },
      { id: 'e2', seq: 6, content: '*She glances at him.* "Not tonight."', role: 'ASSISTANT', createdAt: '' },
    ],
    loading: false,
    loadingOlder: false,
    hasMore: false,
    error: null,
    sending: false,
    loadOlder: vi.fn(),
    send,
  };
});

it('lists the characters here now and earlier threads, newest and unread first', () => {
  render(<PrivateMessagesPanel conversationId="c1" participants={cast} messaging={messaging()} />);

  const here = screen.getByRole('heading', { name: 'Here now' }).closest('section')!;
  const names = within(here).getAllByRole('button').map((button) => button.textContent);
  expect(names[0]).toContain('Bram');
  expect(names[0]).toContain('He winks. "Later."');
  expect(names[1]).toContain('Elara');
  expect(names[1]).toContain('Start a private conversation');
  expect(within(here).getByLabelText('Unread')).toBeInTheDocument();
  expect(within(here).queryByText('Cass')).not.toBeInTheDocument();

  const earlier = screen.getByRole('heading', { name: 'Earlier' }).closest('section')!;
  expect(within(earlier).getByRole('button')).toHaveTextContent('You: Are you there?');
});

it('shows a character writing a private reply', () => {
  render(
    <PrivateMessagesPanel
      conversationId="c1"
      participants={cast}
      messaging={messaging({ drafts: { elara: { messageId: 'x', characterId: 'elara', content: '', isComplete: false } } })}
    />,
  );
  expect(screen.getByRole('button', { name: /Elara/ })).toHaveTextContent('writing…');
});

it('opens a thread, sends a whisper, and goes back to the list', async () => {
  const user = userEvent.setup();
  const data = messaging();
  render(<PrivateMessagesPanel conversationId="c1" participants={cast} messaging={data} />);

  await user.click(screen.getByRole('button', { name: /Elara/ }));
  expect(screen.getByText('Only you and Elara see this')).toBeInTheDocument();
  expect(screen.getByText('Can I trust Bram?')).toBeInTheDocument();
  expect(screen.getByText('She glances at him.')).toBeInTheDocument();
  expect(usePrivateMessageStore.getState().lastSeen['c1:elara']).toBe(6);

  await user.type(screen.getByPlaceholderText('Whisper to Elara…'), 'Meet me outside.{Enter}');
  expect(send).toHaveBeenCalledWith('Meet me outside.');
  expect(data.refreshThreads).toHaveBeenCalled();
  expect(data.clearDraft).toHaveBeenCalledWith('elara');
  expect(screen.getByPlaceholderText('Whisper to Elara…')).toHaveValue('');

  await user.click(screen.getByRole('button', { name: 'All private conversations' }));
  expect(screen.getByRole('heading', { name: 'Here now' })).toBeInTheDocument();
});

it('keeps a thread with an absent character readable but closed', () => {
  usePrivateMessageStore.setState({ openCharacterId: 'dov' });
  render(<PrivateMessagesPanel conversationId="c1" participants={cast} messaging={messaging()} />);

  expect(screen.getByText(/Dov isn't in the scene/)).toBeInTheDocument();
  expect(screen.queryByPlaceholderText(/Whisper to/)).not.toBeInTheDocument();
});

it('streams a live reply into the open thread', () => {
  usePrivateMessageStore.setState({ openCharacterId: 'elara' });
  render(
    <PrivateMessagesPanel
      conversationId="c1"
      participants={cast}
      messaging={messaging({
        drafts: { elara: { messageId: 'e3', characterId: 'elara', content: '<think>hm</think>"Fine."', isComplete: false } },
      })}
    />,
  );
  expect(screen.getByText('"Fine."')).toBeInTheDocument();
  expect(screen.queryByText(/hm/)).not.toBeInTheDocument();
});

it('closes the panel', async () => {
  const user = userEvent.setup();
  render(<PrivateMessagesPanel conversationId="c1" participants={cast} messaging={messaging()} />);
  await user.click(screen.getByRole('button', { name: 'Close private messages' }));
  expect(usePrivateMessageStore.getState().openConversationId).toBeNull();
});

it('shows why a private reply failed', () => {
  usePrivateMessageStore.setState({ openCharacterId: 'elara' });
  render(
    <PrivateMessagesPanel
      conversationId="c1"
      participants={cast}
      messaging={messaging({
        drafts: {
          elara: {
            messageId: 'e3', characterId: 'elara', content: '', isComplete: true,
            error: 'Elara has left the scene and can\'t answer now.',
          },
        },
      })}
    />,
  );
  expect(screen.getByRole('alert')).toHaveTextContent("Elara has left the scene and can't answer now.");
});
