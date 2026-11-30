import { describe, expect, it } from 'vitest';
import { appendDictation, joinSpeech, joinSpeechPieces, speechInputErrorText } from './transcript';

describe('joinSpeech', () => {
  it('joins words with exactly one space', () => {
    expect(joinSpeech('hello ', '  there')).toBe('hello there');
    expect(joinSpeech('', 'there')).toBe('there');
    expect(joinSpeech('hello', '')).toBe('hello');
  });

  it('does not put spaces between Chinese or Japanese pieces', () => {
    expect(joinSpeech('你好', '世界')).toBe('你好世界');
    expect(joinSpeech('こんにちは', '世界')).toBe('こんにちは世界');
  });

  it('keeps spaces for Korean, which is written with them', () => {
    expect(joinSpeech('안녕하세요', '반갑습니다')).toBe('안녕하세요 반갑습니다');
  });
});

describe('joinSpeechPieces', () => {
  it('collapses whitespace inside and between recognizer pieces', () => {
    expect(joinSpeechPieces(['the  cat', ' sat on', '', '   the mat '])).toBe('the cat sat on the mat');
  });
});

describe('appendDictation', () => {
  it('uses the dictation alone for an empty draft', () => {
    expect(appendDictation('   ', ' hi there ', 100)).toBe('hi there');
  });

  it('adds one space after a draft that ends in a word', () => {
    expect(appendDictation('Hello', 'how are you', 100)).toBe('Hello how are you');
  });

  it('keeps a draft’s trailing new line', () => {
    expect(appendDictation('First line\n', 'second line', 100)).toBe('First line\nsecond line');
  });

  it('leaves the draft alone when nothing was said', () => {
    expect(appendDictation('Draft', '  ', 100)).toBe('Draft');
  });

  it('never exceeds the message limit', () => {
    expect(appendDictation('abc', 'defgh', 6)).toBe('abc de');
  });
});

describe('speechInputErrorText', () => {
  it('names the language when it is not supported', () => {
    expect(speechInputErrorText('language-not-supported', 'Greek')).toContain('Greek');
  });

  it('explains a blocked microphone', () => {
    expect(speechInputErrorText('not-allowed', 'English')).toMatch(/blocked/i);
  });
});
