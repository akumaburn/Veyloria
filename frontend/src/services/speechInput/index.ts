export type {
  SpeechInputEngine,
  SpeechInputErrorCode,
  SpeechInputHandlers,
  SpeechInputSession,
  SpeechTranscript,
} from './types';
export { browserSpeechEngine } from './browserSpeechEngine';
export { appendDictation, joinSpeech, speechInputErrorText } from './transcript';
export {
  AUTO_LANGUAGE,
  VOICE_INPUT_LANGUAGES,
  resolveVoiceInputLanguage,
  voiceInputLanguageName,
} from './languages';
