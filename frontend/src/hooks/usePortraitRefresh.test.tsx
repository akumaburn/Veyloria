import { act, renderHook } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

import { useLiveAvatar, usePortraitPolling } from './usePortraitRefresh';

beforeEach(() => { vi.useFakeTimers(); });
afterEach(() => { vi.useRealTimers(); });

it('polls only after the previous poll settles, and stops when inactive', async () => {
  let resolve: () => void = () => {};
  const poll = vi.fn(() => new Promise<void>((done) => { resolve = done; }));
  const { rerender } = renderHook(({ active }) => usePortraitPolling(active, poll), {
    initialProps: { active: true },
  });

  await act(async () => { await vi.advanceTimersByTimeAsync(2500); });
  expect(poll).toHaveBeenCalledTimes(1);
  await act(async () => { await vi.advanceTimersByTimeAsync(10_000); });
  expect(poll).toHaveBeenCalledTimes(1);

  await act(async () => { resolve(); await vi.advanceTimersByTimeAsync(2500); });
  expect(poll).toHaveBeenCalledTimes(2);

  rerender({ active: false });
  await act(async () => { resolve(); await vi.advanceTimersByTimeAsync(10_000); });
  expect(poll).toHaveBeenCalledTimes(2);
});

it('gives up on a render that never finishes', async () => {
  const poll = vi.fn(() => Promise.resolve());
  renderHook(() => usePortraitPolling(true, poll));
  await act(async () => { await vi.advanceTimersByTimeAsync(10 * 60_000); });
  const calls = poll.mock.calls.length;
  await act(async () => { await vi.advanceTimersByTimeAsync(60_000); });
  expect(poll.mock.calls.length).toBe(calls);
});

function useForm(editingId: string | undefined, liveAvatar: string | undefined, initial: string) {
  const [form, setForm] = useState({ avatar: initial });
  useLiveAvatar(editingId, liveAvatar, setForm);
  return { form, setForm };
}

it('takes a newly rendered avatar into an untouched form', () => {
  const { result, rerender } = renderHook(({ live }) => useForm('c1', live, ''), {
    initialProps: { live: '' },
  });
  rerender({ live: 'https://render/view?filename=chatllm_1.png' });
  expect(result.current.form.avatar).toBe('https://render/view?filename=chatllm_1.png');
});

it('keeps an avatar the user typed while the render finished', () => {
  const { result, rerender } = renderHook(({ live }) => useForm('c1', live, ''), {
    initialProps: { live: '' },
  });
  act(() => result.current.setForm({ avatar: 'https://example.com/mine.png' }));
  rerender({ live: 'https://render/view?filename=chatllm_1.png' });
  expect(result.current.form.avatar).toBe('https://example.com/mine.png');
});
