/**
 * Speech input engines turn the user's voice into text for the composer.
 *
 * An engine owns everything recognizer-specific (restarts, platform quirks,
 * result assembly) and reports one cumulative transcript per dictation, so
 * the composer never needs to know which recognizer produced it.
 */

/** Why a dictation stopped without the user asking it to. */
export type SpeechInputErrorCode =
  | 'not-allowed'
  | 'audio-capture'
  | 'network'
  | 'language-not-supported'
  | 'start-failed'
  | 'unknown';

/** Everything heard in one dictation so far. */
export interface SpeechTranscript {
  /** Words the recognizer has settled on. */
  final: string;
  /** Words still being recognized; they may change or disappear. */
  interim: string;
}

export interface SpeechInputHandlers {
  /** The transcript changed. Always cumulative for the whole dictation. */
  onTranscript: (transcript: SpeechTranscript) => void;
  /** The recognizer started or stopped hearing speech (optional signal). */
  onSpeechActivity?: (speaking: boolean) => void;
  /** The dictation failed; `onEnd` follows. */
  onError: (code: SpeechInputErrorCode) => void;
  /** The dictation is over: stopped, aborted, or failed. Called exactly once. */
  onEnd: () => void;
}

export interface SpeechInputSession {
  /** Stops listening and keeps what was heard; the final transcript arrives before `onEnd`. */
  stop: () => void;
  /** Stops immediately and drops pending results. */
  abort: () => void;
}

export interface SpeechInputEngine {
  /** Why this engine cannot run on this page, or null when it can. */
  unavailableReason: () => string | null;
  /** Starts a dictation in a BCP-47 language. Handlers are never called synchronously. */
  start: (language: string, handlers: SpeechInputHandlers) => SpeechInputSession;
}
