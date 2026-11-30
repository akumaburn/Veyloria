/**
 * Speech input through the browser's Web Speech API (SpeechRecognition).
 *
 * Browsers end a recognition session on their own: after a silence, a time
 * limit, or (on Android) after every phrase. One dictation therefore spans as
 * many recognition sessions as it needs, and the text each session settles on
 * is carried into the next so the transcript stays whole.
 *
 * Android Chrome repeats earlier phrases inside later results when
 * `continuous` is on, so there each session listens for one phrase and the
 * dictation restarts it.
 */

import { joinSpeechPieces } from './transcript';
import type {
  SpeechInputEngine,
  SpeechInputErrorCode,
  SpeechInputHandlers,
  SpeechInputSession,
} from './types';

/** A session that ends this soon without hearing anything is a failed start. */
export const QUICK_END_MS = 1000;
/** Failed starts in a row before the dictation gives up instead of looping. */
export const MAX_QUICK_ENDS = 3;
/** How long a stop may wait for the browser's final result before it is forced. */
export const STOP_TIMEOUT_MS = 3000;

interface RecognitionAlternative {
  transcript: string;
}

interface RecognitionResult {
  readonly isFinal: boolean;
  readonly length: number;
  [index: number]: RecognitionAlternative | undefined;
}

interface RecognitionResultList {
  readonly length: number;
  [index: number]: RecognitionResult;
}

export interface RecognitionLike {
  lang: string;
  continuous: boolean;
  interimResults: boolean;
  maxAlternatives: number;
  onresult: ((event: { results: RecognitionResultList }) => void) | null;
  onerror: ((event: { error?: string }) => void) | null;
  onend: (() => void) | null;
  onspeechstart: (() => void) | null;
  onspeechend: (() => void) | null;
  start: () => void;
  stop: () => void;
  abort: () => void;
}

export type RecognitionConstructor = new () => RecognitionLike;

export interface BrowserSpeechEnvironment {
  Recognition: RecognitionConstructor | null;
  secureContext: boolean;
  userAgent: string;
  now: () => number;
}

function browserEnvironment(): BrowserSpeechEnvironment {
  const scope = (typeof window === 'undefined' ? {} : window) as Window & {
    SpeechRecognition?: RecognitionConstructor;
    webkitSpeechRecognition?: RecognitionConstructor;
  };
  return {
    Recognition: scope.SpeechRecognition ?? scope.webkitSpeechRecognition ?? null,
    secureContext: Boolean(scope.isSecureContext),
    userAgent: typeof navigator === 'undefined' ? '' : navigator.userAgent,
    now: () => Date.now(),
  };
}

function errorCode(error: string | undefined): SpeechInputErrorCode {
  switch (error) {
    case 'not-allowed':
    case 'service-not-allowed':
      return 'not-allowed';
    case 'audio-capture':
      return 'audio-capture';
    case 'network':
      return 'network';
    case 'language-not-supported':
      return 'language-not-supported';
    default:
      return 'unknown';
  }
}

/** Errors that end one recognition session but not the dictation. */
const RECOVERABLE_ERRORS = new Set(['no-speech', 'aborted']);

class BrowserDictation implements SpeechInputSession {
  private readonly committed: string[] = [];
  private finals: string[] = [];
  private interim = '';
  private recognition: RecognitionLike | null = null;
  private state: 'running' | 'stopping' | 'ended' = 'running';
  private startedAt = 0;
  private heard = false;
  private quickEnds = 0;
  private stopTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(
    private readonly env: BrowserSpeechEnvironment & { Recognition: RecognitionConstructor },
    private readonly language: string,
    private readonly continuous: boolean,
    private readonly handlers: SpeechInputHandlers,
  ) {}

  begin(): void {
    const recognition = new this.env.Recognition();
    recognition.lang = this.language;
    recognition.continuous = this.continuous;
    recognition.interimResults = true;
    recognition.maxAlternatives = 1;
    const current = () => this.recognition === recognition;
    recognition.onresult = (event) => {
      if (current()) this.readResults(event.results);
    };
    recognition.onerror = (event) => {
      if (current() && !RECOVERABLE_ERRORS.has(event.error ?? '')) this.fail(errorCode(event.error));
    };
    recognition.onend = () => {
      if (current()) this.sessionEnded();
    };
    recognition.onspeechstart = () => {
      if (current()) this.handlers.onSpeechActivity?.(true);
    };
    recognition.onspeechend = () => {
      if (current()) this.handlers.onSpeechActivity?.(false);
    };
    this.recognition = recognition;
    this.startedAt = this.env.now();
    this.heard = false;
    try {
      recognition.start();
    } catch {
      this.fail('start-failed');
    }
  }

  stop(): void {
    if (this.state !== 'running') return;
    this.state = 'stopping';
    const recognition = this.recognition;
    if (!recognition) {
      this.finishLater();
      return;
    }
    // Some browsers never report the end of a stopped session; keep what was heard.
    this.stopTimer = setTimeout(() => {
      if (this.state !== 'stopping') return;
      this.recognition = null;
      this.commitSession();
      this.emit();
      quietly(() => recognition.abort());
      this.finish();
    }, STOP_TIMEOUT_MS);
    quietly(() => recognition.stop());
  }

  abort(): void {
    if (this.state === 'ended') return;
    this.state = 'stopping';
    const recognition = this.recognition;
    this.recognition = null;
    this.finals = [];
    this.interim = '';
    if (recognition) quietly(() => recognition.abort());
    this.finishLater();
  }

  private readResults(results: RecognitionResultList): void {
    const finals: string[] = [];
    const interim: string[] = [];
    for (let index = 0; index < results.length; index += 1) {
      const result = results[index];
      const text = result?.[0]?.transcript ?? '';
      if (result?.isFinal) finals.push(text);
      else interim.push(text);
    }
    this.finals = finals;
    this.interim = joinSpeechPieces(interim);
    if (finals.some((text) => text.trim()) || this.interim) {
      this.heard = true;
      this.quickEnds = 0;
    }
    this.emit();
  }

  private sessionEnded(): void {
    this.recognition = null;
    this.commitSession();
    this.emit();
    if (this.state !== 'running') {
      this.finish();
      return;
    }
    const failedStart = !this.heard && this.env.now() - this.startedAt < QUICK_END_MS;
    this.quickEnds = failedStart ? this.quickEnds + 1 : 0;
    if (this.quickEnds >= MAX_QUICK_ENDS) {
      this.fail('start-failed');
      return;
    }
    this.begin();
  }

  /** Ends the dictation on an error, keeping the text heard so far. */
  private fail(code: SpeechInputErrorCode): void {
    if (this.state === 'ended') return;
    const recognition = this.recognition;
    this.recognition = null;
    this.state = 'stopping';
    this.commitSession();
    if (recognition) quietly(() => recognition.abort());
    setTimeout(() => {
      this.emit();
      this.handlers.onError(code);
      this.finish();
    }, 0);
  }

  /**
   * Carries the session's text into the dictation. Words still pending when a
   * session ends are kept: a browser that ends without settling them would
   * otherwise drop the user's last words.
   */
  private commitSession(): void {
    this.committed.push(...this.finals);
    if (this.interim) this.committed.push(this.interim);
    this.finals = [];
    this.interim = '';
  }

  private emit(): void {
    this.handlers.onTranscript({
      final: joinSpeechPieces([...this.committed, ...this.finals]),
      interim: this.interim,
    });
  }

  private finishLater(): void {
    setTimeout(() => this.finish(), 0);
  }

  private finish(): void {
    if (this.state === 'ended') return;
    this.state = 'ended';
    this.recognition = null;
    if (this.stopTimer !== null) clearTimeout(this.stopTimer);
    this.stopTimer = null;
    this.handlers.onSpeechActivity?.(false);
    this.handlers.onEnd();
  }
}

function quietly(action: () => void): void {
  try {
    action();
  } catch {
    // The recognizer had already stopped.
  }
}

/**
 * Creates the engine. Without an explicit environment it reads the page's own
 * each time, so feature detection reflects the current window.
 */
export function createBrowserSpeechEngine(environment?: BrowserSpeechEnvironment): SpeechInputEngine {
  const current = () => environment ?? browserEnvironment();
  return {
    unavailableReason() {
      const env = current();
      if (!env.Recognition) {
        return 'This browser doesn’t offer speech recognition. Use Chrome or Edge on a computer or Android, or Safari on an iPhone, iPad, or Mac.';
      }
      if (!env.secureContext) {
        return 'Voice input needs a secure connection. Open Veyloria over HTTPS or on localhost.';
      }
      return null;
    },
    start(language, handlers) {
      const env = current();
      if (!env.Recognition || !env.secureContext) {
        throw new Error('Speech recognition is unavailable on this page.');
      }
      const android = /Android/i.test(env.userAgent);
      const dictation = new BrowserDictation(
        { ...env, Recognition: env.Recognition },
        language,
        !android,
        handlers,
      );
      dictation.begin();
      return dictation;
    },
  };
}

export const browserSpeechEngine = createBrowserSpeechEngine();
