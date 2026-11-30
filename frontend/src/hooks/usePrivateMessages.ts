/**
 * Private conversations inside a group chat or roleplay: the viewer's
 * threads, the live replies streaming into them, and one open thread.
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useApolloClient, useMutation, useQuery } from '@apollo/client';
import {
  PRIVATE_MESSAGES_QUERY,
  PRIVATE_THREADS_QUERY,
  SEND_PRIVATE_MESSAGE_MUTATION,
} from '@/graphql/operations';
import type { PrivateMessage, PrivateThread, StreamingMessage } from '@/graphql/types';
import { useWebSocketSubscription } from '@/lib/websocket-client';
import {
  applyPrivateFrame,
  withoutDraft,
  isFromPlayer,
  isUnread,
  seqOf,
  threadKey,
  type PrivateDrafts,
} from '@/lib/privateMessages';
import { usePrivateMessageStore } from '@/stores/privateMessageStore';

const PRIVATE_MESSAGE_STREAM = `
  subscription PrivateMessageStream($conversationId: String!) {
    privateMessageStream(conversationId: $conversationId) {
      id
      content
      streamingContent
      role
      isComplete
      error
      createdAt
      characterId
      privateCharacterId
      displayName
      conversationId
    }
  }
`;

/** Messages of a thread loaded per page. */
export const PRIVATE_PAGE_SIZE = 30;

export interface PrivateMessaging {
  threads: PrivateThread[];
  /** Live replies by character; a draft stays until its saved message is loaded. */
  drafts: PrivateDrafts;
  /** Bumped for a character each time one of its private replies is saved. */
  savedReplies: Readonly<Record<string, number>>;
  unreadByCharacter: Readonly<Record<string, boolean>>;
  unreadCount: number;
  refreshThreads: () => void;
  /** Forget a character's finished or failed draft, such as when the player writes again. */
  clearDraft: (characterId: string) => void;
}

/**
 * The viewer's private threads in a conversation and the live replies to
 * them. Stays subscribed while `enabled`, so a character starting a private
 * conversation is noticed with the panel closed.
 */
export function usePrivateMessaging(
  conversationId: string | undefined,
  enabled: boolean,
  onReplySaved?: (draft: { characterId: string; displayName?: string | null }) => void,
): PrivateMessaging {
  const active = enabled && !!conversationId;
  const { data, refetch } = useQuery<{ privateThreads: PrivateThread[] }>(PRIVATE_THREADS_QUERY, {
    variables: { conversationId },
    skip: !active,
    fetchPolicy: 'cache-and-network',
  });
  const [drafts, setDrafts] = useState<PrivateDrafts>({});
  const [savedReplies, setSavedReplies] = useState<Record<string, number>>({});
  const conversationRef = useRef(conversationId);
  conversationRef.current = conversationId;
  const onReplySavedRef = useRef(onReplySaved);
  onReplySavedRef.current = onReplySaved;
  const refetchRef = useRef(refetch);
  refetchRef.current = refetch;

  useEffect(() => {
    setDrafts({});
    setSavedReplies({});
  }, [conversationId]);

  const acceptFrame = useCallback((payload: { privateMessageStream?: StreamingMessage | null } | null) => {
    const frame = payload?.privateMessageStream;
    if (!frame || !frame.conversationId || frame.conversationId !== conversationRef.current) return;
    setDrafts((current) => applyPrivateFrame(current, frame));
    const characterId = frame.privateCharacterId ?? frame.characterId;
    if (!frame.isComplete || frame.error || !characterId) return;
    setSavedReplies((current) => ({ ...current, [characterId]: (current[characterId] ?? 0) + 1 }));
    void refetchRef.current().catch(() => undefined);
    onReplySavedRef.current?.({ characterId, displayName: frame.displayName });
  }, []);

  useWebSocketSubscription(PRIVATE_MESSAGE_STREAM, { conversationId }, !active, acceptFrame);

  const lastSeen = usePrivateMessageStore((state) => state.lastSeen);
  const threads = useMemo(() => (active ? data?.privateThreads ?? [] : []), [active, data]);
  const unreadByCharacter = useMemo(() => {
    const unread: Record<string, boolean> = {};
    if (!conversationId) return unread;
    for (const thread of threads) {
      const last = thread.lastMessage;
      unread[thread.characterId] = isUnread(
        seqOf(thread.lastSeq),
        lastSeen[threadKey(conversationId, thread.characterId)],
        !last || isFromPlayer(last),
      );
    }
    return unread;
  }, [conversationId, lastSeen, threads]);

  const refreshThreads = useCallback(() => {
    void refetchRef.current().catch(() => undefined);
  }, []);

  const clearDraft = useCallback((characterId: string) => {
    setDrafts((current) => {
      const draft = current[characterId];
      return draft && (draft.isComplete || draft.error) ? withoutDraft(current, characterId) : current;
    });
  }, []);

  return {
    threads,
    drafts,
    savedReplies,
    unreadByCharacter,
    unreadCount: Object.values(unreadByCharacter).filter(Boolean).length,
    refreshThreads,
    clearDraft,
  };
}

export interface PrivateThreadState {
  /** Oldest first. */
  messages: PrivateMessage[];
  loading: boolean;
  loadingOlder: boolean;
  hasMore: boolean;
  error: string | null;
  sending: boolean;
  loadOlder: () => void;
  /** Resolves to the saved message, or null when sending failed. */
  send: (content: string) => Promise<PrivateMessage | null>;
}

interface PrivatePage {
  privateMessages: { items: PrivateMessage[]; hasMore: boolean; cursor?: string | null };
}

function mergeById(older: PrivateMessage[], newer: PrivateMessage[]): PrivateMessage[] {
  const byId = new Map<string, PrivateMessage>();
  for (const message of [...older, ...newer]) byId.set(message.id, message);
  return [...byId.values()].sort((a, b) => seqOf(a.seq) - seqOf(b.seq));
}

/**
 * One private thread. Reloads its newest page whenever `savedReplies` says a
 * reply was saved, and keeps older pages already loaded.
 */
export function usePrivateThread(
  conversationId: string,
  characterId: string,
  savedReplies: number,
): PrivateThreadState {
  const client = useApolloClient();
  const [messages, setMessages] = useState<PrivateMessage[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sendMessage, { loading: sending }] = useMutation<{ sendPrivateMessage: PrivateMessage }>(
    SEND_PRIVATE_MESSAGE_MUTATION,
  );
  const threadRef = useRef(threadKey(conversationId, characterId));
  threadRef.current = threadKey(conversationId, characterId);
  const pagedRef = useRef(false);

  const fetchPage = useCallback(
    (before: string | null) =>
      client.query<PrivatePage>({
        query: PRIVATE_MESSAGES_QUERY,
        variables: { conversationId, characterId, limit: PRIVATE_PAGE_SIZE, before },
        fetchPolicy: 'network-only',
      }),
    [characterId, client, conversationId],
  );

  useEffect(() => {
    setMessages([]);
    setCursor(null);
    setHasMore(false);
    setError(null);
    setLoading(true);
    pagedRef.current = false;
  }, [conversationId, characterId]);

  useEffect(() => {
    const key = threadKey(conversationId, characterId);
    let cancelled = false;
    fetchPage(null)
      .then(({ data }) => {
        if (cancelled || threadRef.current !== key) return;
        const page = data.privateMessages;
        setMessages((current) => mergeById(current, page.items));
        if (!pagedRef.current) {
          setCursor(page.cursor ?? null);
          setHasMore(page.hasMore);
        }
        setError(null);
      })
      .catch(() => {
        if (!cancelled) setError("Couldn't load this conversation.");
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [characterId, conversationId, fetchPage, savedReplies]);

  const loadOlder = useCallback(() => {
    if (!hasMore || !cursor || loadingOlder) return;
    const key = threadRef.current;
    setLoadingOlder(true);
    fetchPage(cursor)
      .then(({ data }) => {
        if (threadRef.current !== key) return;
        const page = data.privateMessages;
        pagedRef.current = true;
        setMessages((current) => mergeById(page.items, current));
        setCursor(page.cursor ?? null);
        setHasMore(page.hasMore);
      })
      .catch(() => setError("Couldn't load earlier messages."))
      .finally(() => setLoadingOlder(false));
  }, [cursor, fetchPage, hasMore, loadingOlder]);

  const send = useCallback(
    async (content: string) => {
      const text = content.trim();
      if (!text) return null;
      try {
        const { data } = await sendMessage({
          variables: { input: { conversationId, characterId, content: text } },
        });
        const sent = data?.sendPrivateMessage;
        if (sent && threadRef.current === threadKey(conversationId, characterId)) {
          setMessages((current) => mergeById(current, [sent]));
        }
        setError(null);
        return sent ?? null;
      } catch (err) {
        setError(err instanceof Error && err.message ? err.message : "Couldn't send your message.");
        return null;
      }
    },
    [characterId, conversationId, sendMessage],
  );

  return { messages, loading, loadingOlder, hasMore, error, sending, loadOlder, send };
}
