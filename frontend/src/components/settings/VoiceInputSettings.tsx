/**
 * Voice Input Settings
 *
 * The language voice input listens for, and whether this browser can do it.
 */

import { Mic } from 'lucide-react';
import { useVoiceInputStore } from '@/stores/voiceInputStore';
import { browserSpeechEngine } from '@/services/speechInput/browserSpeechEngine';
import type { SpeechInputEngine } from '@/services/speechInput/types';
import {
  AUTO_LANGUAGE,
  VOICE_INPUT_LANGUAGES,
  resolveVoiceInputLanguage,
  voiceInputLanguageName,
} from '@/services/speechInput/languages';
import { SettingRow, SettingSection, SettingSelect } from './SettingsComponents';

export const VoiceInputSettings = ({ engine = browserSpeechEngine }: { engine?: SpeechInputEngine }) => {
  const language = useVoiceInputStore((state) => state.language);
  const setLanguage = useVoiceInputStore((state) => state.setLanguage);
  const unavailableReason = engine.unavailableReason();
  const browserLanguage = resolveVoiceInputLanguage(AUTO_LANGUAGE);

  const options = [
    { value: AUTO_LANGUAGE, label: `Browser language: ${voiceInputLanguageName(browserLanguage)}` },
    ...VOICE_INPUT_LANGUAGES.map(({ value, label }) => ({ value, label })),
  ];
  if (!options.some((option) => option.value === language)) {
    options.push({ value: language, label: voiceInputLanguageName(language) });
  }

  return (
    <SettingSection
      title="Voice Input"
      description="Talk instead of typing: the microphone beside the message box turns speech into text you can review, edit, or send."
      icon={Mic}
    >
      <SettingRow
        label="Availability"
        badge={unavailableReason ? 'Unavailable' : 'Ready'}
        badgeVariant={unavailableReason ? 'warning' : 'success'}
        description={unavailableReason
          ?? 'Uses this browser’s speech recognition, which may send audio to the browser maker’s speech service.'}
      >
        {null}
      </SettingRow>
      <SettingRow
        label="Language"
        description="The language you speak. Recognition is most accurate when it matches your accent."
        disabled={Boolean(unavailableReason)}
      >
        <SettingSelect
          value={language}
          onChange={(value) => setLanguage(String(value))}
          options={options}
          className="sm:w-72"
        />
      </SettingRow>
    </SettingSection>
  );
};
