/**
 * Dictation state for the composer: listening, pausing, resuming, and handing
 * the transcript over to be sent or edited, or dropping it.
 *
 * A dictation can span several listening runs (pause and resume). Text from
 * finished runs is kept in `base`; the running engine session supplies the
 * rest. Callbacks from a session the user has since cancelled or replaced are
 * ignored, so a late result can never leak into the next dictation.
 */

import { useCallback, useEffect, useRef, useState } from 'react';
import type { SpeechInputEngine, SpeechInputSession } from '@/services/speechInput/types';
import { joinSpeech, speechInputErrorText } from '@/services/speechInput/transcript';

export type DictationStatus =
  /** No dictation. */
  | 'idle'
  /** Waiting for the user to accept the speech service notice. */
  | 'consent'
  | 'listening'
  /** Listening is ending; the browser is settling the last words. */
  | 'stopping'
  /** Not listening, transcript kept for review. */
  | 'paused';

export interface DictationView {
  status: DictationStatus;
  /** Settled words of the whole dictation. */
  final: string;
  /** Words still being recognized. */
  interim: string;
  /** The recognizer currently hears speech. */
  speaking: boolean;
  /** Why listening stopped on its own, if it did. */
  error: string | null;
  /** Listening time of finished runs. */
  listenedMs: number;
  /** When the current run began, while listening. */
  listeningSince: number | null;
}

export interface UseDictationOptions {
  engine: SpeechInputEngine;
  /** BCP-47 tag to recognize. */
  language: string;
  /** Readable language name for messages. */
  languageName: string;
  /** The speech service notice still needs accepting before the first dictation. */
  needsConsent: boolean;
  onConsentAccepted: () => void;
  /** Called as words arrive, e.g. to keep a typing indicator alive. */
  onActivity?: () => void;
}

export interface UseDictationResult extends DictationView {
  /** Why voice input cannot run here, or null. */
  unavailableReason: string | null;
  /** Opens a new dictation (asking for consent first when needed). */
  open: () => void;
  acceptConsent: () => void;
  pause: () => void;
  resume: () => void;
  /** Drops the dictation and everything heard. */
  cancel: () => void;
  /**
   * Stops listening, waits for the last words, closes the dictation, and
   * resolves its text. Resolves null when the dictation was cancelled meanwhile.
   */
  finish: () => Promise<string | null>;
}

const IDLE: DictationView = {
  status: 'idle',
  final: '',
  interim: '',
  speaking: false,
  error: null,
  listenedMs: 0,
  listeningSince: null,
};

interface RunText {
  base: string;
  final: string;
  interim: string;
}

const EMPTY_TEXT: RunText = { base: '', final: '', interim: '' };

export function useDictation(options: UseDictationOptions): UseDictationResult {
  const { engine, language, languageName, needsConsent } = options;
  const [view, setView] = useState<DictationView>(IDLE);

  // The engine reports into refs so `finish` resolves the exact text heard,
  // independent of React's render timing.
  const textRef = useRef<RunText>(EMPTY_TEXT);
  const runRef = useRef(0);
  const sessionRef = useRef<SpeechInputSession | null>(null);
  const endActionRef = useRef<'pause' | 'finish' | null>(null);
  const finishRef = useRef<((text: string | null) => void) | null>(null);
  const runStartedRef = useRef<number | null>(null);
  const listenedRef = useRef(0);

  const latest = useRef(options);
  latest.current = options;

  const settleFinish = useCallback((text: string | null) => {
    const resolve = finishRef.current;
    finishRef.current = null;
    resolve?.(text);
  }, []);

  const resetToIdle = useCallback(() => {
    runRef.current += 1;
    sessionRef.current = null;
    endActionRef.current = null;
    runStartedRef.current = null;
    listenedRef.current = 0;
    textRef.current = EMPTY_TEXT;
    setView(IDLE);
  }, []);

  const startRun = useCallback(() => {
    const id = runRef.current + 1;
    runRef.current = id;
    const live = () => runRef.current === id;
    const startedAt = Date.now();
    runStartedRef.current = startedAt;
    textRef.current = { ...textRef.current, final: '', interim: '' };
    setView((current) => ({
      ...current,
      status: 'listening',
      speaking: false,
      error: null,
      listeningSince: startedAt,
    }));

    try {
      sessionRef.current = engine.start(language, {
        onTranscript: ({ final, interim }) => {
          if (!live()) return;
          textRef.current = { ...textRef.current, final, interim };
          setView((current) => ({ ...current, final: joinSpeech(textRef.current.base, final), interim }));
          if (final || interim) latest.current.onActivity?.();
        },
        onSpeechActivity: (speaking) => {
          if (live()) setView((current) => ({ ...current, speaking }));
        },
        onError: (code) => {
          if (live()) setView((current) => ({ ...current, error: speechInputErrorText(code, languageName) }));
        },
        onEnd: () => {
          if (!live()) return;
          sessionRef.current = null;
          const { base, final, interim } = textRef.current;
          const text = joinSpeech(base, joinSpeech(final, interim));
          textRef.current = { base: text, final: '', interim: '' };
          if (runStartedRef.current !== null) listenedRef.current += Date.now() - runStartedRef.current;
          runStartedRef.current = null;
          const action = endActionRef.current;
          endActionRef.current = null;
          if (action === 'finish') {
            resetToIdle();
            settleFinish(text);
            return;
          }
          setView((current) => ({
            ...current,
            status: 'paused',
            final: text,
            interim: '',
            speaking: false,
            listenedMs: listenedRef.current,
            listeningSince: null,
          }));
        },
      });
    } catch {
      sessionRef.current = null;
      runStartedRef.current = null;
      setView((current) => ({
        ...current,
        status: 'paused',
        listeningSince: null,
        error: speechInputErrorText('start-failed', languageName),
      }));
    }
  }, [engine, language, languageName, resetToIdle, settleFinish]);

  const stopRun = useCallback((action: 'pause' | 'finish') => {
    const session = sessionRef.current;
    if (!session) return false;
    // A pause never overrides a finish already waiting for the last words.
    if (endActionRef.current === 'finish') return true;
    endActionRef.current = action;
    setView((current) => ({ ...current, status: 'stopping', speaking: false }));
    session.stop();
    return true;
  }, []);

  const open = useCallback(() => {
    if (engine.unavailableReason()) return;
    sessionRef.current?.abort();
    settleFinish(null);
    resetToIdle();
    if (needsConsent) {
      setView({ ...IDLE, status: 'consent' });
      return;
    }
    startRun();
  }, [engine, needsConsent, resetToIdle, settleFinish, startRun]);

  const acceptConsent = useCallback(() => {
    latest.current.onConsentAccepted();
    startRun();
  }, [startRun]);

  const pause = useCallback(() => {
    stopRun('pause');
  }, [stopRun]);

  const resume = useCallback(() => {
    if (!sessionRef.current) startRun();
  }, [startRun]);

  const cancel = useCallback(() => {
    const session = sessionRef.current;
    resetToIdle();
    session?.abort();
    settleFinish(null);
  }, [resetToIdle, settleFinish]);

  const finish = useCallback((): Promise<string | null> => {
    settleFinish(null);
    const pending = new Promise<string | null>((resolve) => {
      finishRef.current = resolve;
    });
    if (endActionRef.current !== null) {
      // Already stopping (a pause); finish when that stop lands.
      endActionRef.current = 'finish';
      return pending;
    }
    if (!stopRun('finish')) {
      const text = textRef.current.base;
      resetToIdle();
      settleFinish(text);
    }
    return pending;
  }, [resetToIdle, settleFinish, stopRun]);

  // A hidden page loses the microphone on mobile; pause instead of failing.
  useEffect(() => {
    if (view.status !== 'listening') return undefined;
    const onVisibility = () => {
      if (document.visibilityState === 'hidden') stopRun('pause');
    };
    document.addEventListener('visibilitychange', onVisibility);
    return () => document.removeEventListener('visibilitychange', onVisibility);
  }, [view.status, stopRun]);

  // Leaving the composer ends the dictation without keeping anything.
  useEffect(() => () => {
    runRef.current += 1;
    sessionRef.current?.abort();
    sessionRef.current = null;
    const resolve = finishRef.current;
    finishRef.current = null;
    resolve?.(null);
  }, []);

  return {
    ...view,
    unavailableReason: engine.unavailableReason(),
    open,
    acceptConsent,
    pause,
    resume,
    cancel,
    finish,
  };
}
