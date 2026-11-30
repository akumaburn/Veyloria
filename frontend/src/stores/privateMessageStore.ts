/**
 * Private Message Store
 *
 * Which private thread is open, and how far the viewer has read each one.
 * Read positions persist in this browser so unread markers survive a reload;
 * the open thread does not.
 */

import { create } from 'zustand';
import { persist } from 'zustand/middleware';
import { immer } from 'zustand/middleware/immer';
import { devtoolsInDev } from '@/lib/storeHelpers';
import { threadKey } from '@/lib/privateMessages';

/** Read positions kept per browser; older ones are dropped first. */
const MAX_READ_POSITIONS = 500;

interface PrivateMessageState {
  /** The conversation whose private messages are open, or null when closed. */
  openConversationId: string | null;
  /** The open thread's character, or null for the thread list. */
  openCharacterId: string | null;
  /** Highest seq the viewer has seen, per thread key. */
  lastSeen: Record<string, number>;
  /** Characters the viewer can message privately, per open conversation. */
  reachable: Record<string, string[]>;
  setReachable: (conversationId: string, characterIds: string[]) => void;
  open: (conversationId: string, characterId?: string | null) => void;
  showThreadList: () => void;
  close: () => void;
  markSeen: (conversationId: string, characterId: string, seq: number) => void;
}

export const usePrivateMessageStore = create<PrivateMessageState>()(
  devtoolsInDev(
    persist(
      immer((set) => ({
        openConversationId: null,
        openCharacterId: null,
        lastSeen: {},
        reachable: {},
        setReachable: (conversationId, characterIds) => set((state) => {
          if (characterIds.length === 0) delete state.reachable[conversationId];
          else state.reachable[conversationId] = characterIds;
        }),
        open: (conversationId, characterId = null) => set((state) => {
          state.openConversationId = conversationId;
          state.openCharacterId = characterId;
        }),
        showThreadList: () => set((state) => {
          state.openCharacterId = null;
        }),
        close: () => set((state) => {
          state.openConversationId = null;
          state.openCharacterId = null;
        }),
        markSeen: (conversationId, characterId, seq) => set((state) => {
          const key = threadKey(conversationId, characterId);
          if ((state.lastSeen[key] ?? 0) >= seq) return;
          delete state.lastSeen[key];
          state.lastSeen[key] = seq;
          const keys = Object.keys(state.lastSeen);
          for (const stale of keys.slice(0, Math.max(0, keys.length - MAX_READ_POSITIONS))) {
            delete state.lastSeen[stale];
          }
        }),
      })),
      {
        name: 'private-message-storage',
        partialize: (state) => ({ lastSeen: state.lastSeen }),
      },
    ),
    { name: 'private-message-store' },
  ),
);
