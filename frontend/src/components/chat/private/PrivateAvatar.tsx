import { displayAvatar } from '@/lib/avatar';
import { cn } from '@/lib/utils';

interface PrivateAvatarProps {
  name: string;
  avatar?: string | null;
  className?: string;
}

/** A character's small round avatar, or its initial when it has none. */
export function PrivateAvatar({ name, avatar, className }: PrivateAvatarProps) {
  const src = displayAvatar(avatar);
  if (src) {
    return <img src={src} alt="" className={cn('shrink-0 rounded-full object-cover', className)} />;
  }
  return (
    <span
      aria-hidden="true"
      className={cn(
        'flex shrink-0 items-center justify-center rounded-full bg-muted text-xs font-semibold uppercase text-muted-foreground',
        className,
      )}
    >
      {name.charAt(0)}
    </span>
  );
}
