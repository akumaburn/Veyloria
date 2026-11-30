/**
 * Text assembly for dictation: joining recognizer pieces and merging the
 * result into an existing draft without doubling or losing spaces.
 */

import type { SpeechInputErrorCode } from './types';

/**
 * Scripts written without spaces between words: Han, Hiragana, Katakana, and
 * CJK punctuation. Hangul is spaced, so it is not included.
 */
const UNSPACED_SCRIPT = /[\u3000-\u303f\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\uff00-\uffef]/;

/** Joins two pieces of speech text with one space, or none between unspaced scripts. */
export function joinSpeech(left: string, right: string): string {
  const a = left.replace(/\s+$/, '');
  const b = right.replace(/^\s+/, '');
  if (!a) return b;
  if (!b) return a;
  const unspaced = UNSPACED_SCRIPT.test(a.slice(-1)) || UNSPACED_SCRIPT.test(b[0]);
  return unspaced ? `${a}${b}` : `${a} ${b}`;
}

/** Joins recognizer pieces in order, collapsing inner runs of whitespace. */
export function joinSpeechPieces(pieces: readonly string[]): string {
  return pieces
    .map((piece) => piece.replace(/\s+/g, ' ').trim())
    .reduce((text, piece) => joinSpeech(text, piece), '');
}

/**
 * Places dictated text after the draft already in the composer. A draft that
 * ends in whitespace (a new line, say) keeps it; otherwise one space separates
 * them. The result never exceeds `maxLength`.
 */
export function appendDictation(draft: string, dictated: string, maxLength: number): string {
  const spoken = dictated.trim();
  if (!spoken) return draft.slice(0, maxLength);
  const merged = !draft.trim()
    ? spoken
    : /\s$/.test(draft)
      ? `${draft}${spoken}`
      : joinSpeech(draft, spoken);
  return merged.slice(0, maxLength);
}

/** Plain copy for a dictation that stopped on its own. */
export function speechInputErrorText(code: SpeechInputErrorCode, languageName: string): string {
  switch (code) {
    case 'not-allowed':
      return 'Microphone access is blocked. Allow it in your browser’s site settings, then try again.';
    case 'audio-capture':
      return 'No microphone was found. Check that one is connected and not in use by another app.';
    case 'network':
      return 'Your browser’s speech service could not be reached. Check your connection and try again.';
    case 'language-not-supported':
      return `This browser can’t recognize ${languageName}. Choose another language in Settings › Voice.`;
    case 'start-failed':
      return 'Voice input could not start. Try again.';
    default:
      return 'Voice input stopped unexpectedly. Try again.';
  }
}
