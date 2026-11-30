import { beforeEach, expect, it } from 'vitest';
import { usePrivateMessageStore } from './privateMessageStore';

beforeEach(() => {
  usePrivateMessageStore.setState({ openConversationId: null, openCharacterId: null, lastSeen: {}, reachable: {} });
});

it('opens a thread, returns to the list, and closes', () => {
  const store = usePrivateMessageStore.getState();
  store.open('c1', 'elara');
  expect(usePrivateMessageStore.getState()).toMatchObject({ openConversationId: 'c1', openCharacterId: 'elara' });
  store.showThreadList();
  expect(usePrivateMessageStore.getState()).toMatchObject({ openConversationId: 'c1', openCharacterId: null });
  store.close();
  expect(usePrivateMessageStore.getState().openConversationId).toBeNull();
});

it('only moves a read position forward', () => {
  const { markSeen } = usePrivateMessageStore.getState();
  markSeen('c1', 'elara', 10);
  markSeen('c1', 'elara', 4);
  expect(usePrivateMessageStore.getState().lastSeen['c1:elara']).toBe(10);
});

it('tracks who can be reached and forgets an empty cast', () => {
  const { setReachable } = usePrivateMessageStore.getState();
  setReachable('c1', ['elara', 'bram']);
  expect(usePrivateMessageStore.getState().reachable.c1).toEqual(['elara', 'bram']);
  setReachable('c1', []);
  expect(usePrivateMessageStore.getState().reachable.c1).toBeUndefined();
});

it('persists read positions but not the open thread', () => {
  usePrivateMessageStore.getState().open('c1', 'elara');
  usePrivateMessageStore.getState().markSeen('c1', 'elara', 7);
  const { partialize } = usePrivateMessageStore.persist.getOptions();
  expect(partialize?.(usePrivateMessageStore.getState())).toEqual({ lastSeen: { 'c1:elara': 7 } });
});
