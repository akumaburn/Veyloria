import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import ReactMarkdown from 'react-markdown';
import { Loader2, Lock } from 'lucide-react';
import { ChatInput } from '@/components/chat/ChatInput';
import type { PrivateMessage } from '@/graphql/types';
import { usePrivateThread } from '@/hooks/usePrivateMessages';
import { isFromPlayer, seqOf, visibleReply, type PrivateDraft } from '@/lib/privateMessages';
import { cn } from '@/lib/utils';
import { usePrivateMessageStore } from '@/stores/privateMessageStore';
import { PrivateAvatar } from './PrivateAvatar';

interface PrivateThreadViewProps {
  conversationId: string;
  characterId: string;
  name: string;
  avatar?: string | null;
  present: boolean;
  draft?: PrivateDraft;
  savedReplies: number;
  onSent: () => void;
}

/** Distance from the bottom, in pixels, within which new text keeps the view pinned. */
const PIN_THRESHOLD = 80;

function Bubble({ fromPlayer, children }: { fromPlayer: boolean; children: React.ReactNode }) {
  return (
    <div className={cn('flex', fromPlayer ? 'justify-end' : 'justify-start')}>
      <div
        className={cn(
          'max-w-[85%] rounded-2xl px-3.5 py-2 text-sm leading-relaxed',
          fromPlayer
            ? 'rounded-br-md bg-primary/10 text-foreground'
            : 'rounded-bl-md border border-border/50 bg-card text-foreground',
        )}
      >
        {children}
      </div>
    </div>
  );
}

function Prose({ text, fromPlayer }: { text: string; fromPlayer: boolean }) {
  return (
    <div
      className={cn(
        'prose prose-sm message-prose max-w-none break-words',
        fromPlayer && 'message-prose-user',
        '[&>*:first-child]:mt-0 [&>*:last-child]:mb-0',
      )}
    >
      <ReactMarkdown allowedElements={['p', 'em', 'strong', 'br', 'ul', 'ol', 'li', 'blockquote']} unwrapDisallowed>
        {text}
      </ReactMarkdown>
    </div>
  );
}

function Waiting({ label }: { label: string }) {
  return (
    <div className="flex justify-start" role="status">
      <div className="flex items-center gap-2 rounded-2xl rounded-bl-md border border-border/50 bg-card px-3.5 py-2.5 text-xs text-muted-foreground">
        <span className="flex gap-1" aria-hidden="true">
          {[0, 150, 300].map((delay) => (
            <span
              key={delay}
              className="h-1.5 w-1.5 rounded-full bg-primary animate-typing-dot"
              style={{ animationDelay: `${delay}ms` }}
            />
          ))}
        </span>
        {label}
      </div>
    </div>
  );
}

/** One private conversation with a character: its history, the live reply, and a composer. */
export function PrivateThreadView({
  conversationId,
  characterId,
  name,
  avatar,
  present,
  draft,
  savedReplies,
  onSent,
}: PrivateThreadViewProps) {
  const thread = usePrivateThread(conversationId, characterId, savedReplies);
  const markSeen = usePrivateMessageStore((state) => state.markSeen);
  const [value, setValue] = useState('');
  const scrollRef = useRef<HTMLDivElement>(null);
  const pinnedRef = useRef(true);
  const restoreRef = useRef<{ height: number; top: number } | null>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  // Messages sent from this view; only those show a pending reply, so a
  // reply that failed before a reload does not look pending forever.
  const [sentHere, setSentHere] = useState<ReadonlySet<string>>(() => new Set());

  const liveDraft = draft && !thread.messages.some((message) => message.id === draft.messageId) ? draft : undefined;
  const draftText = liveDraft ? visibleReply(liveDraft.content) : '';
  const last: PrivateMessage | undefined = thread.messages[thread.messages.length - 1];
  const awaitingReply = !liveDraft && !!last && isFromPlayer(last) && sentHere.has(last.id) && !thread.error;

  const newestSeq = useMemo(
    () => thread.messages.reduce((max, message) => Math.max(max, seqOf(message.seq)), 0),
    [thread.messages],
  );
  useEffect(() => {
    if (newestSeq > 0) markSeen(conversationId, characterId, newestSeq);
  }, [characterId, conversationId, markSeen, newestSeq]);

  useEffect(() => {
    if (present) inputRef.current?.focus({ preventScroll: true });
  }, [characterId, present]);

  // Earlier messages keep the reader's place; new text keeps the view at the
  // bottom unless the reader scrolled up.
  useLayoutEffect(() => {
    const node = scrollRef.current;
    if (!node) return;
    const restore = restoreRef.current;
    if (restore) {
      if (thread.loadingOlder) return;
      node.scrollTop = node.scrollHeight - restore.height + restore.top;
      restoreRef.current = null;
      return;
    }
    if (pinnedRef.current) node.scrollTop = node.scrollHeight;
  }, [thread.messages, thread.loadingOlder, draftText, awaitingReply]);

  const onScroll = () => {
    const node = scrollRef.current;
    if (!node) return;
    pinnedRef.current = node.scrollHeight - node.scrollTop - node.clientHeight < PIN_THRESHOLD;
    if (node.scrollTop < 40 && thread.hasMore && !thread.loadingOlder && !restoreRef.current) {
      restoreRef.current = { height: node.scrollHeight, top: node.scrollTop };
      thread.loadOlder();
    }
  };

  const send = async (dictated?: string) => {
    const content = (dictated ?? value).trim();
    if (!content || thread.sending) return;
    pinnedRef.current = true;
    const sent = await thread.send(content);
    if (sent) {
      setSentHere((ids) => new Set(ids).add(sent.id));
      if (dictated === undefined) setValue('');
      onSent();
    }
  };

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <div
        ref={scrollRef}
        onScroll={onScroll}
        className="min-h-0 flex-1 space-y-2.5 overflow-y-auto overscroll-contain px-3 py-4"
        aria-live="polite"
        aria-busy={thread.loading}
      >
        {thread.loadingOlder && (
          <div className="flex justify-center py-1 text-muted-foreground">
            <Loader2 size={14} className="animate-spin" aria-label="Loading earlier messages" />
          </div>
        )}

        {thread.loading && thread.messages.length === 0 ? (
          <div className="flex h-full items-center justify-center text-muted-foreground">
            <Loader2 size={16} className="animate-spin" aria-label="Loading conversation" />
          </div>
        ) : thread.messages.length === 0 && !liveDraft ? (
          <div className="flex h-full flex-col items-center justify-center gap-3 px-6 text-center">
            <PrivateAvatar name={name} avatar={avatar} className="h-14 w-14 text-base" />
            <p className="text-sm text-muted-foreground">
              {present
                ? `Say something only ${name} will hear. The others won't know.`
                : `${name} isn't here right now.`}
            </p>
          </div>
        ) : (
          thread.messages.map((message) => {
            const fromPlayer = isFromPlayer(message);
            return (
              <Bubble key={message.id} fromPlayer={fromPlayer}>
                <Prose text={fromPlayer ? message.content : visibleReply(message.content)} fromPlayer={fromPlayer} />
              </Bubble>
            );
          })
        )}

        {liveDraft && (liveDraft.error ? (
          <p role="alert" className="px-1 text-xs text-destructive">
            {liveDraft.error}
          </p>
        ) : draftText ? (
          <Bubble fromPlayer={false}>
            <Prose text={draftText} fromPlayer={false} />
          </Bubble>
        ) : (
          <Waiting label={`${name} is answering…`} />
        ))}

        {awaitingReply && <Waiting label={`${name} will answer soon…`} />}
      </div>

      {thread.error && (
        <p role="alert" className="border-t border-border/50 px-4 py-2 text-xs text-destructive">
          {thread.error}
        </p>
      )}

      <div className="shrink-0 border-t border-border/50 px-2 pb-2 pt-2">
        {present ? (
          <ChatInput
            ref={inputRef}
            value={value}
            onChange={setValue}
            onSend={(dictated) => void send(dictated)}
            isDisabled={thread.sending}
            placeholder={`Whisper to ${name}…`}
            showCharacterCount={false}
          />
        ) : (
          <p className="flex items-center justify-center gap-1.5 px-3 py-2.5 text-center text-xs text-muted-foreground">
            <Lock size={12} aria-hidden="true" />
            {name} isn&apos;t in the scene. You can read this conversation but not add to it.
          </p>
        )}
      </div>
    </div>
  );
}
