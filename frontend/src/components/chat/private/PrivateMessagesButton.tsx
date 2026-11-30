import { MessageSquareLock } from 'lucide-react';
import { cn } from '@/lib/utils';

interface PrivateMessagesButtonProps {
  open: boolean;
  unreadCount: number;
  onToggle: () => void;
  className?: string;
}

/** Opens the private conversations of a group chat; a dot counts unread threads. */
export function PrivateMessagesButton({ open, unreadCount, onToggle, className }: PrivateMessagesButtonProps) {
  const label = unreadCount > 0
    ? `Private messages, ${unreadCount} unread`
    : 'Private messages';
  return (
    <button
      type="button"
      onClick={onToggle}
      aria-pressed={open}
      aria-label={label}
      title="Private messages"
      className={cn(
        'relative inline-flex h-10 w-10 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 md:h-9 md:w-9',
        open ? 'bg-primary/10 text-primary' : 'text-muted-foreground hover:bg-accent hover:text-foreground',
        className,
      )}
    >
      <MessageSquareLock size={20} aria-hidden="true" />
      {unreadCount > 0 && (
        <span
          aria-hidden="true"
          className="absolute right-1 top-1 flex h-4 min-w-4 items-center justify-center rounded-full bg-primary px-1 text-[10px] font-semibold leading-none text-primary-foreground ring-2 ring-background"
        >
          {unreadCount > 9 ? '9+' : unreadCount}
        </span>
      )}
    </button>
  );
}
