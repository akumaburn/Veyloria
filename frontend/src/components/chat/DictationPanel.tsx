/**
 * The composer while the user talks: a live preview of the message that will
 * be sent, and the choices to discard it, pause, edit it as text, or send it.
 */

import { forwardRef, useEffect, useRef, useState } from 'react';
import { AlertCircle, Mic, Pause, PencilLine, Send, X } from 'lucide-react';
import { cn } from '@/lib/utils';
import type { DictationStatus } from '@/hooks/useDictation';

export interface DictationPanelProps {
  status: Exclude<DictationStatus, 'idle'>;
  /** Text already in the composer; the dictation is added after it. */
  draft: string;
  final: string;
  interim: string;
  speaking: boolean;
  error: string | null;
  listenedMs: number;
  listeningSince: number | null;
  languageTag: string;
  languageName: string;
  canSend: boolean;
  /** Why sending is not possible right now, shown on the send button. */
  sendBlockedReason?: string;
  onAcceptConsent: () => void;
  onCancel: () => void;
  onPause: () => void;
  onResume: () => void;
  onEdit: () => void;
  onSend: () => void;
}

function formatDuration(ms: number): string {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

/** Ticks once a second while listening; renders only its own text. */
const ListeningTime = ({ listenedMs, listeningSince }: { listenedMs: number; listeningSince: number | null }) => {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (listeningSince === null) return undefined;
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [listeningSince]);
  const total = listenedMs + (listeningSince === null ? 0 : Math.max(0, now - listeningSince));
  return <span className="dictation-time" aria-hidden="true">{formatDuration(total)}</span>;
};

const STATUS_LABEL: Record<Exclude<DictationStatus, 'idle' | 'consent'>, string> = {
  listening: 'Listening',
  stopping: 'Finishing',
  paused: 'Paused',
};

export const DictationPanel = forwardRef<HTMLDivElement, DictationPanelProps>((props, ref) => {
  const {
    status, draft, final, interim, speaking, error, listenedMs, listeningSince,
    languageTag, languageName, canSend, sendBlockedReason,
    onAcceptConsent, onCancel, onPause, onResume, onEdit, onSend,
  } = props;
  const transcriptRef = useRef<HTMLDivElement>(null);
  const consentRef = useRef<HTMLButtonElement>(null);

  // Keep the newest words in view as the preview grows.
  useEffect(() => {
    const transcript = transcriptRef.current;
    if (transcript) transcript.scrollTop = transcript.scrollHeight;
  }, [final, interim]);

  useEffect(() => {
    if (status === 'consent') consentRef.current?.focus();
  }, [status]);

  if (status === 'consent') {
    return (
      <div ref={ref} className="dictation dictation-consent" role="group" aria-labelledby="dictation-consent-title" tabIndex={-1}>
        <div className="dictation-consent-icon" aria-hidden="true"><Mic size={20} /></div>
        <div className="dictation-consent-copy">
          <p id="dictation-consent-title" className="dictation-consent-title">Talk instead of typing</p>
          <p className="dictation-consent-text">
            Your browser turns what you say into text, and may send the audio to its maker’s speech
            service to do it. You can review and edit every message before it is sent.
          </p>
        </div>
        <div className="dictation-consent-actions">
          <button type="button" className="dictation-btn dictation-btn-ghost" onClick={onCancel}>Not now</button>
          <button ref={consentRef} type="button" className="dictation-btn dictation-btn-primary" onClick={onAcceptConsent}>
            <Mic size={18} aria-hidden="true" />
            Start talking
          </button>
        </div>
      </div>
    );
  }

  const listening = status === 'listening';
  const stopping = status === 'stopping';
  const dictated = final || interim;
  const hasMessage = Boolean(draft.trim() || dictated.trim());
  const draftJoiner = draft && dictated && !/\s$/.test(draft) ? ' ' : '';
  const finalJoiner = final && interim ? ' ' : '';
  const sendLabel = canSend ? 'Send message' : sendBlockedReason ?? 'Send message';

  return (
    <div
      ref={ref}
      className="dictation"
      role="group"
      aria-label={`Voice input in ${languageName}`}
      tabIndex={-1}
      data-status={status}
    >
      <div ref={transcriptRef} className="dictation-transcript" aria-label="Message preview">
        {draft && <span className="dictation-draft">{draft}</span>}
        {draftJoiner}
        {final && <span className="dictation-final">{final}</span>}
        {finalJoiner}
        {interim && <span className="dictation-interim">{interim}</span>}
        {listening && dictated && <span className="dictation-caret" aria-hidden="true" />}
        {!dictated && (
          <span className="dictation-placeholder">
            {listening ? 'Start speaking…' : stopping ? 'Catching your last words…' : 'Nothing heard yet. Resume to keep talking.'}
          </span>
        )}
      </div>

      {error && (
        <p className="dictation-error" role="alert">
          <AlertCircle size={14} aria-hidden="true" className="shrink-0" />
          <span>{error}</span>
        </p>
      )}

      <div className="dictation-controls">
        <button
          type="button"
          className="dictation-btn dictation-btn-icon"
          onClick={onCancel}
          aria-label="Discard voice message"
          title="Discard (Esc)"
        >
          <X size={20} aria-hidden="true" />
        </button>

        <div className="dictation-status" aria-live="polite">
          <span
            className={cn('dictation-signal', speaking && 'dictation-signal-speaking')}
            data-state={status}
            aria-hidden="true"
          />
          <span className="dictation-status-label">{STATUS_LABEL[status]}</span>
          <ListeningTime listenedMs={listenedMs} listeningSince={listeningSince} />
          <span className="dictation-lang" title={`Listening for ${languageName}`}>{languageTag}</span>
        </div>

        <div className="dictation-actions">
          {listening || stopping ? (
            <button
              type="button"
              className="dictation-btn dictation-btn-icon"
              onClick={onPause}
              disabled={stopping}
              aria-label="Pause listening"
              title="Pause listening"
            >
              <Pause size={20} aria-hidden="true" />
            </button>
          ) : (
            <button
              type="button"
              className="dictation-btn dictation-btn-icon dictation-btn-resume"
              onClick={onResume}
              aria-label="Resume listening"
              title="Resume listening"
            >
              <Mic size={20} aria-hidden="true" />
            </button>
          )}
          <button
            type="button"
            className="dictation-btn dictation-btn-outline"
            onClick={onEdit}
            disabled={stopping}
            aria-label="Edit as text"
            title="Edit as text"
          >
            <PencilLine size={18} aria-hidden="true" />
            <span className="dictation-btn-label">Edit</span>
          </button>
          <button
            type="button"
            className="dictation-btn dictation-btn-primary"
            onClick={onSend}
            disabled={stopping || !hasMessage || !canSend}
            aria-label={sendLabel}
            title={canSend ? 'Send (Enter)' : sendLabel}
          >
            <Send size={18} aria-hidden="true" />
            <span className="dictation-btn-label">Send</span>
          </button>
        </div>
      </div>
    </div>
  );
});

DictationPanel.displayName = 'DictationPanel';
