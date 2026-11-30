import { forwardRef, useRef, useEffect, useCallback, useState } from 'react';
import { Send, Paperclip, StopCircle, X, AlertCircle, Loader2, Mic } from 'lucide-react';
import { cn } from '@/lib/utils';
import { useDictation } from '@/hooks/useDictation';
import { useVoiceInputStore } from '@/stores/voiceInputStore';
import { browserSpeechEngine } from '@/services/speechInput/browserSpeechEngine';
import type { SpeechInputEngine } from '@/services/speechInput/types';
import { appendDictation } from '@/services/speechInput/transcript';
import { resolveVoiceInputLanguage, voiceInputLanguageName } from '@/services/speechInput/languages';
import { DictationPanel } from './DictationPanel';

// Maximum message length in characters
const MAX_MESSAGE_LENGTH = 32768;

export interface ChatInputProps {
  value: string;
  onChange: (value: string) => void;
  /** Sends the composer's value, or `content` when the message was dictated. */
  onSend: (content?: string) => void;
  onStop?: () => void;
  isGenerating?: boolean;
  isDisabled?: boolean;
  placeholder?: string;
  attachments?: File[];
  onAttachmentsChange?: (files: File[]) => void;
  onFileSelect?: (files: File[]) => void;
  acceptedFileTypes?: string;
  showCharacterCount?: boolean;
  className?: string;
  /** Group chat specific */
  isPaused?: boolean;
  currentSpeakerName?: string;
  processingLabel?: string;
  /** Speech recognizer for voice input; the browser's by default. */
  speechEngine?: SpeechInputEngine;
  /** Voice input is about to listen: stop audio that the microphone would pick up. */
  onVoiceInputStart?: () => void;
  /** Words are arriving from voice input. */
  onVoiceActivity?: () => void;
}

/** How long a voice input notice stays beside the composer. */
const VOICE_NOTICE_MS = 8000;

/** Elements that act on Enter themselves while the voice panel is open. */
const ENTER_OWNERS = 'button, a[href], input, textarea, select, [contenteditable="true"], [role="option"], [role="menuitem"]';

export const ChatInput = forwardRef<HTMLTextAreaElement, ChatInputProps>(
  (
    {
      value,
      onChange,
      onSend,
      onStop,
      isGenerating = false,
      isDisabled = false,
      placeholder = 'Message…',
      attachments = [],
      onAttachmentsChange,
      onFileSelect,
      acceptedFileTypes = 'image/*,.pdf,.txt,.md,.json',
      showCharacterCount = true,
      className,
      isPaused = false,
      currentSpeakerName,
      processingLabel,
      speechEngine = browserSpeechEngine,
      onVoiceInputStart,
      onVoiceActivity,
    },
    ref
  ) => {
    const textareaRef = useRef<HTMLTextAreaElement | null>(null);
    const fileInputRef = useRef<HTMLInputElement>(null);
    const micButtonRef = useRef<HTMLButtonElement>(null);
    const dictationPanelRef = useRef<HTMLDivElement>(null);
    const [isFocused, setIsFocused] = useState(false);
    const [voiceNotice, setVoiceNotice] = useState<string | null>(null);

    const languageChoice = useVoiceInputStore((state) => state.language);
    const privacyNoticeAccepted = useVoiceInputStore((state) => state.privacyNoticeAccepted);
    const acceptPrivacyNotice = useVoiceInputStore((state) => state.acceptPrivacyNotice);
    const voiceLanguage = resolveVoiceInputLanguage(languageChoice);
    const voiceLanguageName = voiceInputLanguageName(voiceLanguage);
    const dictation = useDictation({
      engine: speechEngine,
      language: voiceLanguage,
      languageName: voiceLanguageName,
      needsConsent: !privacyNoticeAccepted,
      onConsentAccepted: acceptPrivacyNotice,
      onActivity: onVoiceActivity,
    });
    const dictating = dictation.status !== 'idle';

    // Combine refs
    const combinedRef = useCallback(
      (node: HTMLTextAreaElement | null) => {
        textareaRef.current = node;
        if (ref) {
          if (typeof ref === 'function') {
            ref(node);
          } else {
            ref.current = node;
          }
        }
      },
      [ref]
    );

    // Auto-resize textarea
    useEffect(() => {
      const textarea = textareaRef.current;
      if (!textarea) return;

      const resize = () => {
        textarea.style.height = 'auto';
        textarea.style.height = `${Math.min(textarea.scrollHeight, 200)}px`;
      };
      resize();

      // Reflow existing text when the viewport or surrounding panels change width.
      if (typeof ResizeObserver === 'undefined') return;
      let previousWidth = textarea.clientWidth;
      const observer = new ResizeObserver(() => {
        if (textarea.clientWidth === previousWidth) return;
        previousWidth = textarea.clientWidth;
        resize();
      });
      observer.observe(textarea);
      return () => observer.disconnect();
    }, [value]);

    // Focus textarea when not generating
    useEffect(() => {
      if (textareaRef.current && !isGenerating && !isDisabled) {
        textareaRef.current.focus();
      }
    }, [isGenerating, isDisabled]);

    const handleInputChange = (e: React.ChangeEvent<HTMLTextAreaElement>) => {
      const newValue = e.target.value;
      if (newValue.length <= MAX_MESSAGE_LENGTH) {
        onChange(newValue);
      }
    };

    const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
      if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
        e.preventDefault();
        if (!isGenerating && !isDisabled && !isPaused && (value.trim() || attachments.length > 0)) {
          onSend();
        }
      }
    };

    const handleFileSelect = (e: React.ChangeEvent<HTMLInputElement>) => {
      const files = Array.from(e.target.files || []);
      if (files.length > 0) {
        onFileSelect?.(files);
      }
      if (fileInputRef.current) {
        fileInputRef.current.value = '';
      }
    };

    const removeAttachment = (index: number) => {
      const newAttachments = attachments.filter((_, i) => i !== index);
      onAttachmentsChange?.(newAttachments);
    };

    // Message length calculations
    const messageLength = value.length;
    const isNearLimit = messageLength > MAX_MESSAGE_LENGTH * 0.9;
    const isAtLimit = messageLength >= MAX_MESSAGE_LENGTH;
    const canSend = (value.trim() || attachments.length > 0) && !isGenerating && !isDisabled && !isPaused;
    const composerLocked = isGenerating || isDisabled || isPaused;
    const voiceUnavailable = dictation.unavailableReason;

    // Read inside async handlers: a dictation settles after the props it began with.
    const latestRef = useRef({ value, composerLocked, onChange, onSend });
    latestRef.current = { value, composerLocked, onChange, onSend };
    const dictationActionRef = useRef(false);

    const focusTextareaAtEnd = () => {
      const textarea = textareaRef.current;
      if (!textarea) return;
      textarea.focus();
      const end = textarea.value.length;
      textarea.setSelectionRange(end, end);
    };

    const startVoiceInput = () => {
      if (voiceUnavailable) {
        setVoiceNotice(voiceUnavailable);
        return;
      }
      if (composerLocked) return;
      setVoiceNotice(null);
      onVoiceInputStart?.();
      // Close the on-screen keyboard so the preview has the room.
      textareaRef.current?.blur();
      dictation.open();
    };

    const cancelVoiceInput = () => {
      dictation.cancel();
      requestAnimationFrame(() => micButtonRef.current?.focus());
    };

    const editVoiceInput = async () => {
      if (dictationActionRef.current) return;
      dictationActionRef.current = true;
      try {
        const spoken = await dictation.finish();
        if (spoken === null) return;
        const { value: draft, onChange: change } = latestRef.current;
        change(appendDictation(draft, spoken, MAX_MESSAGE_LENGTH));
        requestAnimationFrame(focusTextareaAtEnd);
      } finally {
        dictationActionRef.current = false;
      }
    };

    const sendVoiceInput = async () => {
      if (dictationActionRef.current) return;
      dictationActionRef.current = true;
      try {
        const spoken = await dictation.finish();
        if (spoken === null) return;
        const { value: draft, composerLocked: locked, onChange: change, onSend: send } = latestRef.current;
        const content = appendDictation(draft, spoken, MAX_MESSAGE_LENGTH);
        if (!content.trim()) return;
        if (locked) {
          // The conversation moved on while the last words settled: keep the text for later.
          change(content);
          setVoiceNotice('Your message is in the box. Send it when the reply finishes.');
          return;
        }
        // The box holds the message until the send is accepted, so a refused send loses nothing.
        change(content);
        send(content);
      } finally {
        dictationActionRef.current = false;
      }
    };

    // A notice explains itself once; it should not linger over later typing.
    useEffect(() => {
      if (!voiceNotice) return undefined;
      const timer = setTimeout(() => setVoiceNotice(null), VOICE_NOTICE_MS);
      return () => clearTimeout(timer);
    }, [voiceNotice]);

    // Move focus into the panel so its keys work and screen readers follow.
    useEffect(() => {
      if (dictation.status === 'listening' || dictation.status === 'paused') {
        const panel = dictationPanelRef.current;
        if (panel && !panel.contains(document.activeElement)) panel.focus();
      }
    }, [dictation.status]);

    // Escape discards and Enter sends while the panel is open. Capture runs
    // first so other Escape handlers (an expanded map) leave it alone.
    const dictatedSomething = Boolean(value.trim() || dictation.final.trim() || dictation.interim.trim());
    const voiceSendReady = !composerLocked && dictatedSomething
      && (dictation.status === 'listening' || dictation.status === 'paused');
    const keyActionsRef = useRef({ cancelVoiceInput, sendVoiceInput, voiceSendReady });
    keyActionsRef.current = { cancelVoiceInput, sendVoiceInput, voiceSendReady };
    useEffect(() => {
      if (!dictating) return undefined;
      const onKeyDown = (event: KeyboardEvent) => {
        if (event.defaultPrevented || event.isComposing) return;
        // Keys belong to the panel only while focus is in it or nowhere in
        // particular; a menu or dialog opened meanwhile keeps its own Escape.
        const target = event.target instanceof Element ? event.target : null;
        const inPanel = Boolean(target && dictationPanelRef.current?.contains(target));
        const unfocused = !target || target === document.body || target === document.documentElement;
        if (!inPanel && !unfocused) return;
        if (event.key === 'Escape') {
          event.preventDefault();
          keyActionsRef.current.cancelVoiceInput();
          return;
        }
        if (event.key !== 'Enter' || event.shiftKey || event.altKey || event.ctrlKey || event.metaKey) return;
        if (event.repeat || target?.closest(ENTER_OWNERS)) return;
        event.preventDefault();
        if (keyActionsRef.current.voiceSendReady) void keyActionsRef.current.sendVoiceInput();
      };
      window.addEventListener('keydown', onKeyDown, true);
      return () => window.removeEventListener('keydown', onKeyDown, true);
    }, [dictating]);

    // Dynamic placeholder
    const dynamicPlaceholder = isGenerating
      ? processingLabel || (currentSpeakerName
        ? `${currentSpeakerName} is responding...`
        : 'AI is responding...')
      : isPaused
        ? 'Conversation paused...'
        : placeholder;

    return (
      <div className={cn('chat-input-container', className)}>
        {/* Attachments preview */}
        {attachments.length > 0 && (
          <div className="chat-input-attachments">
            {attachments.map((file, index) => (
              <div key={index} className="chat-input-attachment">
                <Paperclip size={14} className="text-muted-foreground flex-shrink-0" />
                <span className="truncate max-w-[120px]">{file.name}</span>
                <button
                  onClick={() => removeAttachment(index)}
                  className="chat-input-attachment-remove"
                  aria-label={`Remove ${file.name}`}
                >
                  <X size={14} />
                </button>
              </div>
            ))}
          </div>
        )}

        {/* Voice input notice */}
        {voiceNotice && (
          <div className="chat-input-notice" role="status">
            <Mic size={14} aria-hidden="true" className="shrink-0" />
            <span className="min-w-0 flex-1">{voiceNotice}</span>
            <button
              type="button"
              onClick={() => setVoiceNotice(null)}
              className="chat-input-notice-dismiss"
              aria-label="Dismiss notice"
            >
              <X size={14} />
            </button>
          </div>
        )}

        {/* Main input area */}
        <div
          className={cn(
            'chat-input-wrapper',
            dictating && 'chat-input-wrapper-dictating',
            isFocused && !dictating && 'chat-input-wrapper-focused',
            isGenerating && !dictating && 'chat-input-wrapper-generating',
            isDisabled && 'chat-input-wrapper-disabled'
          )}
        >
          {dictation.status !== 'idle' && (
            <DictationPanel
              ref={dictationPanelRef}
              status={dictation.status}
              draft={value}
              final={dictation.final}
              interim={dictation.interim}
              speaking={dictation.speaking}
              error={dictation.error}
              listenedMs={dictation.listenedMs}
              listeningSince={dictation.listeningSince}
              languageTag={voiceLanguage}
              languageName={voiceLanguageName}
              canSend={!composerLocked}
              sendBlockedReason={isPaused ? 'Conversation paused' : 'Wait for the reply to finish'}
              onAcceptConsent={dictation.acceptConsent}
              onCancel={cancelVoiceInput}
              onPause={dictation.pause}
              onResume={dictation.resume}
              onEdit={() => void editVoiceInput()}
              onSend={() => void sendVoiceInput()}
            />
          )}

          {/* Textarea container: stays mounted under the voice panel so its size and ref hold */}
          <div className="chat-input-textarea-container" hidden={dictating}>
            <textarea
              ref={combinedRef}
              value={value}
              onChange={handleInputChange}
              onKeyDown={handleKeyDown}
              onFocus={() => setIsFocused(true)}
              onBlur={() => setIsFocused(false)}
              placeholder={dynamicPlaceholder}
              disabled={isGenerating || isDisabled || isPaused}
              className="chat-input-textarea"
              rows={1}
              maxLength={MAX_MESSAGE_LENGTH}
              aria-label="Message input"
            />
          </div>

          {/* Action buttons */}
          <div className="chat-input-actions" hidden={dictating}>
            {/* Attachment button */}
            <button
              onClick={() => fileInputRef.current?.click()}
              disabled={isGenerating || isDisabled || !onFileSelect}
              className="chat-input-action-btn"
              aria-label="Attach file"
              title="Attach file"
            >
              <Paperclip size={20} />
            </button>

            <input
              ref={fileInputRef}
              type="file"
              multiple
              onChange={handleFileSelect}
              className="hidden"
              accept={acceptedFileTypes}
            />

            {/* Voice input */}
            <button
              ref={micButtonRef}
              type="button"
              onClick={startVoiceInput}
              disabled={composerLocked}
              aria-disabled={voiceUnavailable ? true : undefined}
              className={cn('chat-input-action-btn', voiceUnavailable && 'chat-input-action-btn-unavailable')}
              aria-label={voiceUnavailable ? `Voice input unavailable: ${voiceUnavailable}` : 'Speak your message'}
              title={voiceUnavailable ?? 'Speak your message'}
            >
              <Mic size={20} />
            </button>

            {/* Send/Stop button */}
            {isGenerating ? (
              <button
                onClick={onStop}
                className="chat-input-stop-btn"
                aria-label="Stop generation"
                title="Stop generation"
              >
                <StopCircle size={20} />
              </button>
            ) : (
              <button
                type="button"
                onClick={() => onSend()}
                disabled={!canSend}
                className={cn(
                  'chat-input-send-btn',
                  canSend && 'chat-input-send-btn-active'
                )}
                aria-label="Send message"
                title="Send message"
              >
                <Send size={20} />
              </button>
            )}
          </div>
        </div>

        {/* Footer info */}
        <div className="chat-input-footer">
          <div className="chat-input-hints">
            <kbd className="chat-input-kbd">Enter</kbd>
            <span>to send</span>
            <span className="text-border">|</span>
            {dictating ? (
              <>
                <kbd className="chat-input-kbd">Esc</kbd>
                <span>to discard</span>
              </>
            ) : (
              <>
                <kbd className="chat-input-kbd">Shift + Enter</kbd>
                <span>for new line</span>
              </>
            )}
            {isGenerating && (
              <>
                <span className="text-border">|</span>
                <span className="chat-input-status">
                  <Loader2 size={12} className="animate-spin" />
                  {processingLabel || (currentSpeakerName ? `${currentSpeakerName} is typing...` : 'AI is typing...')}
                </span>
              </>
            )}
          </div>

          {/* Character counter */}
          {showCharacterCount && messageLength > 0 && !dictating && (
            <div
              className={cn(
                'chat-input-counter',
                isAtLimit && 'chat-input-counter-limit',
                isNearLimit && !isAtLimit && 'chat-input-counter-warning'
              )}
            >
              {isNearLimit && <AlertCircle size={12} />}
              <span>
                {messageLength.toLocaleString()} / {MAX_MESSAGE_LENGTH.toLocaleString()}
              </span>
            </div>
          )}
        </div>
      </div>
    );
  }
);

ChatInput.displayName = 'ChatInput';

/**
 * Minimal variant for embedding in tight spaces
 */
export interface ChatInputMinimalProps {
  value: string;
  onChange: (value: string) => void;
  onSend: () => void;
  isGenerating?: boolean;
  placeholder?: string;
  className?: string;
}

export const ChatInputMinimal = ({
  value,
  onChange,
  onSend,
  isGenerating = false,
  placeholder = 'Type a message...',
  className,
}: ChatInputMinimalProps) => {
  const handleKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing && value.trim() && !isGenerating) {
      e.preventDefault();
      onSend();
    }
  };

  return (
    <div className={cn('chat-input-minimal', className)}>
      <input
        type="text"
        value={value}
        onChange={(e) => onChange(e.target.value)}
        onKeyDown={handleKeyDown}
        placeholder={placeholder}
        disabled={isGenerating}
        className="chat-input-minimal-input"
        aria-label="Message input"
      />
      <button
        onClick={onSend}
        disabled={!value.trim() || isGenerating}
        aria-label="Send message"
        className={cn(
          'chat-input-minimal-btn',
          value.trim() && !isGenerating && 'chat-input-minimal-btn-active'
        )}
      >
        {isGenerating ? <Loader2 size={18} className="animate-spin" /> : <Send size={18} />}
      </button>
    </div>
  );
};

export default ChatInput;
