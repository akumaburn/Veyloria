/**
 * Voice Input Store
 *
 * Per-device voice input preferences. They stay in this browser: the
 * microphone and the speech service belong to the device, not the account.
 */

import { create } from 'zustand';
import { persist } from 'zustand/middleware';
import { immer } from 'zustand/middleware/immer';
import { devtoolsInDev } from '@/lib/storeHelpers';
import { AUTO_LANGUAGE } from '@/services/speechInput/languages';

interface VoiceInputState {
  /** BCP-47 tag to recognize, or "auto" for the browser's language. */
  language: string;
  /** The user has read that the browser's speech service may receive their audio. */
  privacyNoticeAccepted: boolean;
  setLanguage: (language: string) => void;
  acceptPrivacyNotice: () => void;
}

export const useVoiceInputStore = create<VoiceInputState>()(
  devtoolsInDev(
    persist(
      immer((set) => ({
        language: AUTO_LANGUAGE,
        privacyNoticeAccepted: false,
        setLanguage: (language) => set((state) => {
          state.language = language.trim() || AUTO_LANGUAGE;
        }),
        acceptPrivacyNotice: () => set((state) => {
          state.privacyNoticeAccepted = true;
        }),
      })),
      {
        name: 'voice-input-storage',
        partialize: (state) => ({
          language: state.language,
          privacyNoticeAccepted: state.privacyNoticeAccepted,
        }),
      },
    ),
    { name: 'voice-input-store' },
  ),
);
