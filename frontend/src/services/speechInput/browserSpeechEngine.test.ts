import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  MAX_QUICK_ENDS,
  QUICK_END_MS,
  STOP_TIMEOUT_MS,
  createBrowserSpeechEngine,
  type BrowserSpeechEnvironment,
  type RecognitionLike,
} from './browserSpeechEngine';
import type { SpeechInputHandlers, SpeechTranscript } from './types';

type Piece = [text: string, isFinal: boolean];

class FakeRecognition implements RecognitionLike {
  static instances: FakeRecognition[] = [];
  static failStart = false;
  lang = '';
  continuous = false;
  interimResults = false;
  maxAlternatives = 0;
  onresult: RecognitionLike['onresult'] = null;
  onerror: RecognitionLike['onerror'] = null;
  onend: RecognitionLike['onend'] = null;
  onspeechstart: RecognitionLike['onspeechstart'] = null;
  onspeechend: RecognitionLike['onspeechend'] = null;
  started = false;
  stopped = false;
  aborted = false;

  constructor() {
    FakeRecognition.instances.push(this);
  }

  start() {
    if (FakeRecognition.failStart) throw new Error('InvalidStateError');
    this.started = true;
  }

  stop() {
    this.stopped = true;
  }

  abort() {
    this.aborted = true;
  }

  /** Delivers the session's whole result list, as browsers do. */
  results(...pieces: Piece[]) {
    const list = pieces.map(([transcript, isFinal]) => Object.assign([{ transcript }], { isFinal }));
    this.onresult?.({ results: list as never });
  }

  end() {
    this.onend?.();
  }

  error(error: string) {
    this.onerror?.({ error });
  }
}

let clock = 0;

function environment(overrides: Partial<BrowserSpeechEnvironment> = {}): BrowserSpeechEnvironment {
  return {
    Recognition: FakeRecognition,
    secureContext: true,
    userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/140',
    now: () => clock,
    ...overrides,
  };
}

function recorder() {
  const transcripts: SpeechTranscript[] = [];
  const handlers: SpeechInputHandlers & { errors: string[]; ended: number } = {
    errors: [],
    ended: 0,
    onTranscript: (transcript) => transcripts.push(transcript),
    onError: (code) => handlers.errors.push(code),
    onEnd: () => {
      handlers.ended += 1;
    },
  };
  return { handlers, transcripts, last: () => transcripts[transcripts.length - 1] };
}

const latest = () => FakeRecognition.instances[FakeRecognition.instances.length - 1];

beforeEach(() => {
  vi.useFakeTimers();
  FakeRecognition.instances = [];
  FakeRecognition.failStart = false;
  clock = 0;
});

afterEach(() => {
  vi.useRealTimers();
});

describe('availability', () => {
  it('explains a browser without speech recognition', () => {
    const engine = createBrowserSpeechEngine(environment({ Recognition: null }));
    expect(engine.unavailableReason()).toMatch(/doesn’t offer speech recognition/);
  });

  it('explains an insecure page', () => {
    const engine = createBrowserSpeechEngine(environment({ secureContext: false }));
    expect(engine.unavailableReason()).toMatch(/secure connection/);
  });

  it('is available on a secure page with recognition', () => {
    expect(createBrowserSpeechEngine(environment()).unavailableReason()).toBeNull();
  });
});

describe('a dictation', () => {
  it('listens continuously with interim results in the chosen language', () => {
    createBrowserSpeechEngine(environment()).start('fr-FR', recorder().handlers);
    expect(latest()).toMatchObject({ lang: 'fr-FR', continuous: true, interimResults: true, started: true });
  });

  it('reports settled and pending words from the whole result list', () => {
    const { handlers, last } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['hello there', true], [' how are', false]);
    expect(last()).toEqual({ final: 'hello there', interim: 'how are' });
    latest().results(['hello there', true], [' how are you', true]);
    expect(last()).toEqual({ final: 'hello there how are you', interim: '' });
  });

  it('keeps the text when the browser ends a session on its own and restarts', () => {
    const { handlers, last } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    const first = latest();
    first.results(['first part', true]);
    clock += 5000;
    first.end();
    expect(FakeRecognition.instances).toHaveLength(2);
    latest().results(['second part', false]);
    expect(last()).toEqual({ final: 'first part', interim: 'second part' });
    expect(handlers.ended).toBe(0);
  });

  it('treats silence as a pause, not a failure', () => {
    const { handlers } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    clock += 8000;
    latest().error('no-speech');
    latest().end();
    expect(handlers.errors).toEqual([]);
    expect(FakeRecognition.instances).toHaveLength(2);
  });

  it('listens one phrase per session on Android, where continuous results repeat', () => {
    const { handlers, last } = recorder();
    const engine = createBrowserSpeechEngine(environment({ userAgent: 'Mozilla/5.0 (Linux; Android 15) Chrome/140 Mobile' }));
    engine.start('en-US', handlers);
    expect(latest().continuous).toBe(false);
    latest().results(['good morning', true]);
    clock += 3000;
    latest().end();
    latest().results(['to you', true]);
    expect(last()).toEqual({ final: 'good morning to you', interim: '' });
  });

  it('gives up after repeated sessions that end at once without hearing anything', () => {
    const { handlers } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    for (let attempt = 0; attempt < MAX_QUICK_ENDS; attempt += 1) {
      clock += QUICK_END_MS / 2;
      latest().end();
    }
    vi.runAllTimers();
    expect(handlers.errors).toEqual(['start-failed']);
    expect(handlers.ended).toBe(1);
    expect(FakeRecognition.instances).toHaveLength(MAX_QUICK_ENDS);
  });
});

describe('stopping', () => {
  it('waits for the browser’s last words, then ends once', () => {
    const { handlers, last } = recorder();
    const session = createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['almost', false]);
    session.stop();
    expect(latest().stopped).toBe(true);
    latest().results(['almost done', true]);
    latest().end();
    expect(last()).toEqual({ final: 'almost done', interim: '' });
    expect(handlers.ended).toBe(1);
    expect(FakeRecognition.instances).toHaveLength(1);
  });

  it('keeps unsettled words when the session ends without settling them', () => {
    const { handlers, last } = recorder();
    const session = createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['kept', true], ['last words', false]);
    session.stop();
    latest().end();
    expect(last()).toEqual({ final: 'kept last words', interim: '' });
  });

  it('ends on its own when the browser never reports the end of a stopped session', () => {
    const { handlers, last } = recorder();
    const session = createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['still pending', false]);
    session.stop();
    vi.advanceTimersByTime(STOP_TIMEOUT_MS);
    expect(last()).toEqual({ final: 'still pending', interim: '' });
    expect(latest().aborted).toBe(true);
    expect(handlers.ended).toBe(1);
    latest().end();
    expect(handlers.ended).toBe(1);
  });

  it('drops everything on abort and still ends once', () => {
    const { handlers } = recorder();
    const session = createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['discard me', false]);
    session.abort();
    latest().end();
    vi.runAllTimers();
    expect(latest().aborted).toBe(true);
    expect(handlers.ended).toBe(1);
  });
});

describe('failures', () => {
  it('reports a blocked microphone and keeps what was heard', () => {
    const { handlers, last } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    latest().results(['heard this', false]);
    latest().error('not-allowed');
    latest().end();
    vi.runAllTimers();
    expect(handlers.errors).toEqual(['not-allowed']);
    expect(last()).toEqual({ final: 'heard this', interim: '' });
    expect(handlers.ended).toBe(1);
    expect(FakeRecognition.instances).toHaveLength(1);
  });

  it('reports a recognizer that refuses to start, asynchronously', () => {
    FakeRecognition.failStart = true;
    const { handlers } = recorder();
    createBrowserSpeechEngine(environment()).start('en-US', handlers);
    expect(handlers.errors).toEqual([]);
    vi.runAllTimers();
    expect(handlers.errors).toEqual(['start-failed']);
    expect(handlers.ended).toBe(1);
  });

  it('refuses to start where it is unavailable', () => {
    const engine = createBrowserSpeechEngine(environment({ Recognition: null }));
    expect(() => engine.start('en-US', recorder().handlers)).toThrow();
  });
});
