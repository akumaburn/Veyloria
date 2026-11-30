/**
 * Languages offered for voice input. Values are BCP-47 tags accepted by the
 * Web Speech API in Chrome, Edge, and Safari.
 */

export const AUTO_LANGUAGE = 'auto';

export const VOICE_INPUT_LANGUAGES = [
  { value: 'en-US', label: 'English (United States)' },
  { value: 'en-GB', label: 'English (United Kingdom)' },
  { value: 'en-AU', label: 'English (Australia)' },
  { value: 'en-CA', label: 'English (Canada)' },
  { value: 'en-IN', label: 'English (India)' },
  { value: 'es-ES', label: 'Spanish (Spain)' },
  { value: 'es-MX', label: 'Spanish (Mexico)' },
  { value: 'fr-FR', label: 'French (France)' },
  { value: 'fr-CA', label: 'French (Canada)' },
  { value: 'de-DE', label: 'German' },
  { value: 'it-IT', label: 'Italian' },
  { value: 'pt-BR', label: 'Portuguese (Brazil)' },
  { value: 'pt-PT', label: 'Portuguese (Portugal)' },
  { value: 'nl-NL', label: 'Dutch' },
  { value: 'sv-SE', label: 'Swedish' },
  { value: 'da-DK', label: 'Danish' },
  { value: 'nb-NO', label: 'Norwegian' },
  { value: 'fi-FI', label: 'Finnish' },
  { value: 'pl-PL', label: 'Polish' },
  { value: 'cs-CZ', label: 'Czech' },
  { value: 'el-GR', label: 'Greek' },
  { value: 'ru-RU', label: 'Russian' },
  { value: 'uk-UA', label: 'Ukrainian' },
  { value: 'tr-TR', label: 'Turkish' },
  { value: 'ar-SA', label: 'Arabic' },
  { value: 'he-IL', label: 'Hebrew' },
  { value: 'hi-IN', label: 'Hindi' },
  { value: 'id-ID', label: 'Indonesian' },
  { value: 'vi-VN', label: 'Vietnamese' },
  { value: 'th-TH', label: 'Thai' },
  { value: 'ja-JP', label: 'Japanese' },
  { value: 'ko-KR', label: 'Korean' },
  { value: 'zh-CN', label: 'Chinese, Mandarin (Simplified)' },
  { value: 'zh-TW', label: 'Chinese, Mandarin (Traditional)' },
] as const;

const FALLBACK_LANGUAGE = 'en-US';

/** The tag to recognize: the chosen one, or the browser's own language for "auto". */
export function resolveVoiceInputLanguage(choice: string, browserLanguage?: string): string {
  if (choice && choice !== AUTO_LANGUAGE) return choice;
  const detected = browserLanguage ?? (typeof navigator !== 'undefined' ? navigator.language : '');
  return detected?.trim() || FALLBACK_LANGUAGE;
}

/** A readable name for a tag, e.g. "English (United Kingdom)". */
export function voiceInputLanguageName(tag: string): string {
  const listed = VOICE_INPUT_LANGUAGES.find((language) => language.value.toLowerCase() === tag.toLowerCase());
  if (listed) return listed.label;
  try {
    return new Intl.DisplayNames(undefined, { type: 'language' }).of(tag) ?? tag;
  } catch {
    return tag;
  }
}
