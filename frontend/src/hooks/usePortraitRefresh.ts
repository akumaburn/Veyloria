import { useEffect, useRef, type Dispatch, type SetStateAction } from 'react';

const POLL_INTERVAL_MS = 2500;
/** A render still queued after this long is stuck; polling stops until the status changes. */
const POLL_LIMIT_MS = 10 * 60_000;

/**
 * Calls `poll` every few seconds while `active` holds. Each poll starts only after
 * the previous one settles, so slow responses never stack or land out of order.
 */
export function usePortraitPolling(active: boolean, poll: () => Promise<unknown>) {
  const pollRef = useRef(poll);
  pollRef.current = poll;

  useEffect(() => {
    if (!active) return undefined;
    let cancelled = false;
    let timer: number | undefined;
    const deadline = Date.now() + POLL_LIMIT_MS;
    const tick = async () => {
      try {
        await pollRef.current();
      } catch (error) {
        console.error('Failed to refresh portrait status:', error);
      }
      if (!cancelled && Date.now() < deadline) timer = window.setTimeout(tick, POLL_INTERVAL_MS);
    };
    timer = window.setTimeout(tick, POLL_INTERVAL_MS);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [active]);
}

/**
 * Carries an avatar that finishes rendering while the editor is open into the
 * form, unless the user has already changed the avatar field themselves, so
 * saving never writes the stale avatar back over the new render.
 */
export function useLiveAvatar<T extends { avatar?: string }>(
  editingId: string | undefined,
  liveAvatar: string | null | undefined,
  setFormData: Dispatch<SetStateAction<T>>,
) {
  const shown = useRef<{ id: string | undefined; avatar: string }>({ id: undefined, avatar: '' });

  useEffect(() => {
    const avatar = liveAvatar || '';
    if (shown.current.id !== editingId) {
      shown.current = { id: editingId, avatar };
      return;
    }
    if (!editingId || avatar === shown.current.avatar) return;
    const previous = shown.current.avatar;
    shown.current = { id: editingId, avatar };
    setFormData((form) => ((form.avatar || '') === previous ? { ...form, avatar } : form));
  }, [editingId, liveAvatar, setFormData]);
}
