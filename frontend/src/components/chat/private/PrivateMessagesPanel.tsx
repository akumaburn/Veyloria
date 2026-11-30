import { useMemo } from 'react';
import { ChevronLeft, Lock, MessageSquareLock, X } from 'lucide-react';
import type { ConversationCharacter } from '@/graphql/types';
import type { PrivateMessaging } from '@/hooks/usePrivateMessages';
import { isFromPlayer, isPresent, previewText, seqOf } from '@/lib/privateMessages';
import { cn } from '@/lib/utils';
import { usePrivateMessageStore } from '@/stores/privateMessageStore';
import { PrivateAvatar } from './PrivateAvatar';
import { PrivateThreadView } from './PrivateThreadView';

type CastMember = Pick<ConversationCharacter, 'isActive' | 'isIntroduced'> & {
  character: { id: string; name: string; avatar?: string | null };
};

interface PrivateMessagesPanelProps {
  conversationId: string;
  participants: CastMember[];
  messaging: PrivateMessaging;
}

interface ThreadRow {
  characterId: string;
  name: string;
  avatar?: string | null;
  present: boolean;
  preview: string | null;
  lastSeq: number;
  unread: boolean;
  writing: boolean;
}

const headerButton =
  'inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-lg text-muted-foreground transition-colors duration-150 hover:bg-accent hover:text-foreground';

/**
 * Private conversations beside the group scene. From md up it is a side
 * panel next to the transcript; on phones it takes the transcript's place.
 */
export function PrivateMessagesPanel({ conversationId, participants, messaging }: PrivateMessagesPanelProps) {
  const openCharacterId = usePrivateMessageStore((state) => state.openCharacterId);
  const open = usePrivateMessageStore((state) => state.open);
  const showThreadList = usePrivateMessageStore((state) => state.showThreadList);
  const close = usePrivateMessageStore((state) => state.close);
  const { threads, drafts, unreadByCharacter, savedReplies, refreshThreads, clearDraft } = messaging;

  const rows = useMemo<ThreadRow[]>(() => {
    const byId = new Map<string, ThreadRow>();
    for (const member of participants) {
      byId.set(member.character.id, {
        characterId: member.character.id,
        name: member.character.name,
        avatar: member.character.avatar,
        present: isPresent(member),
        preview: null,
        lastSeq: 0,
        unread: false,
        writing: false,
      });
    }
    for (const thread of threads) {
      const row = byId.get(thread.characterId);
      if (!row) continue;
      const last = thread.lastMessage;
      row.preview = last ? `${isFromPlayer(last) ? 'You: ' : ''}${previewText(last.content)}` : null;
      row.lastSeq = seqOf(thread.lastSeq);
      row.unread = unreadByCharacter[thread.characterId] === true;
    }
    for (const draft of Object.values(drafts)) {
      const row = byId.get(draft.characterId);
      if (row && !draft.isComplete) row.writing = true;
    }
    return [...byId.values()]
      .filter((row) => row.present || row.lastSeq > 0)
      .sort((a, b) => Number(b.present) - Number(a.present) || b.lastSeq - a.lastSeq || a.name.localeCompare(b.name));
  }, [drafts, participants, threads, unreadByCharacter]);

  const openRow = openCharacterId ? rows.find((row) => row.characterId === openCharacterId) : undefined;
  const here = rows.filter((row) => row.present);
  const away = rows.filter((row) => !row.present);

  return (
    <aside
      aria-label="Private messages"
      className={cn(
        'absolute inset-0 z-20 flex h-full w-full min-w-0 flex-col bg-background',
        'md:static md:z-auto md:w-[380px] md:shrink-0 md:border-l md:border-border/50 md:bg-background-secondary/30',
      )}
    >
      <header className="flex h-14 shrink-0 items-center gap-2 border-b border-border/50 px-2">
        {openRow ? (
          <>
            <button type="button" onClick={showThreadList} className={headerButton} aria-label="All private conversations">
              <ChevronLeft size={18} />
            </button>
            <PrivateAvatar name={openRow.name} avatar={openRow.avatar} className="h-8 w-8" />
            <div className="min-w-0 flex-1">
              <h2 className="truncate text-sm font-semibold text-foreground">{openRow.name}</h2>
              <p className="flex items-center gap-1 truncate text-2xs text-muted-foreground">
                <Lock size={10} aria-hidden="true" />
                Only you and {openRow.name} see this
              </p>
            </div>
          </>
        ) : (
          <div className="flex min-w-0 flex-1 items-center gap-2 pl-2">
            <MessageSquareLock size={16} className="shrink-0 text-muted-foreground" aria-hidden="true" />
            <h2 className="truncate text-sm font-semibold text-foreground">Private messages</h2>
          </div>
        )}
        <button type="button" onClick={close} className={headerButton} aria-label="Close private messages">
          <X size={18} />
        </button>
      </header>

      {openRow ? (
        <PrivateThreadView
          key={openRow.characterId}
          conversationId={conversationId}
          characterId={openRow.characterId}
          name={openRow.name}
          avatar={openRow.avatar}
          present={openRow.present}
          draft={drafts[openRow.characterId]}
          savedReplies={savedReplies[openRow.characterId] ?? 0}
          onSent={() => {
            clearDraft(openRow.characterId);
            refreshThreads();
          }}
        />
      ) : (
        <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain">
          <p className="px-4 pb-1 pt-3 text-xs leading-relaxed text-muted-foreground">
            Talk with one character without the others hearing. They remember what you tell them, and may come to you first.
          </p>
          {rows.length === 0 ? (
            <p className="px-4 py-8 text-center text-sm text-muted-foreground">Nobody is in the scene yet.</p>
          ) : (
            <>
              <ThreadSection title="Here now" rows={here} onOpen={(id) => open(conversationId, id)} />
              <ThreadSection title="Earlier" rows={away} onOpen={(id) => open(conversationId, id)} />
            </>
          )}
        </div>
      )}
    </aside>
  );
}

function ThreadSection({ title, rows, onOpen }: { title: string; rows: ThreadRow[]; onOpen: (characterId: string) => void }) {
  if (rows.length === 0) return null;
  return (
    <section className="pt-2">
      <h3 className="px-4 pb-1 text-2xs font-medium uppercase tracking-wide text-muted-foreground">{title}</h3>
      <ul>
        {rows.map((row) => (
          <li key={row.characterId}>
            <button
              type="button"
              onClick={() => onOpen(row.characterId)}
              className="flex w-full items-center gap-3 px-4 py-2.5 text-left transition-colors duration-150 hover:bg-accent focus-visible:bg-accent focus-visible:outline-none"
            >
              <PrivateAvatar
                name={row.name}
                avatar={row.avatar}
                className={cn('h-10 w-10', !row.present && 'opacity-60 grayscale')}
              />
              <span className="min-w-0 flex-1">
                <span className={cn('block truncate text-sm', row.unread ? 'font-semibold text-foreground' : 'font-medium text-foreground')}>
                  {row.name}
                </span>
                <span className={cn('block truncate text-xs', row.unread ? 'text-foreground' : 'text-muted-foreground')}>
                  {row.writing ? <span className="italic">writing…</span> : row.preview ?? 'Start a private conversation'}
                </span>
              </span>
              {row.unread && (
                <span className="h-2.5 w-2.5 shrink-0 rounded-full bg-primary" aria-label="Unread" />
              )}
            </button>
          </li>
        ))}
      </ul>
    </section>
  );
}
