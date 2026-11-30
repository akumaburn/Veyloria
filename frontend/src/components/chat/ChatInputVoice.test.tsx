import { useState } from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ChatInput } from './ChatInput';
import { useVoiceInputStore } from '@/stores/voiceInputStore';
import type { SpeechInputEngine, SpeechInputHandlers } from '@/services/speechInput/types';

/** An engine the test drives by hand: it speaks through the handlers of its latest session. */
function fakeEngine(unavailable: string | null = null) {
  const sessions: { language: string; handlers: SpeechInputHandlers; stop: ReturnType<typeof vi.fn>; abort: ReturnType<typeof vi.fn> }[] = [];
  const engine: SpeechInputEngine = {
    unavailableReason: () => unavailable,
    start: (language, handlers) => {
      const session = { language, handlers, stop: vi.fn(), abort: vi.fn() };
      sessions.push(session);
      return { stop: session.stop, abort: session.abort };
    },
  };
  const current = () => sessions[sessions.length - 1];
  return {
    engine,
    sessions,
    say: (final: string, interim = '') => act(() => current().handlers.onTranscript({ final, interim })),
    end: () => act(() => current().handlers.onEnd()),
    fail: (code: Parameters<SpeechInputHandlers['onError']>[0]) => act(() => {
      current().handlers.onError(code);
      current().handlers.onEnd();
    }),
  };
}

function Composer(props: {
  engine: SpeechInputEngine;
  initial?: string;
  onSend?: (content?: string) => void;
  onVoiceInputStart?: () => void;
  isGenerating?: boolean;
}) {
  const [value, setValue] = useState(props.initial ?? '');
  return (
    <ChatInput
      value={value}
      onChange={setValue}
      onSend={props.onSend ?? vi.fn()}
      speechEngine={props.engine}
      onVoiceInputStart={props.onVoiceInputStart}
      isGenerating={props.isGenerating}
    />
  );
}

const mic = () => screen.getByRole('button', { name: 'Speak your message' });
const textbox = () => screen.getByLabelText('Message input') as HTMLTextAreaElement;
const preview = () => screen.getByLabelText('Message preview');

beforeEach(() => {
  useVoiceInputStore.setState({ language: 'en-GB', privacyNoticeAccepted: true });
});

describe('voice input in the composer', () => {
  it('asks once about the speech service before the first dictation', () => {
    useVoiceInputStore.setState({ privacyNoticeAccepted: false });
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} />);
    fireEvent.click(mic());
    expect(screen.getByText('Talk instead of typing')).toBeInTheDocument();
    expect(voice.sessions).toHaveLength(0);
    fireEvent.click(screen.getByRole('button', { name: 'Start talking' }));
    expect(voice.sessions).toHaveLength(1);
    expect(useVoiceInputStore.getState().privacyNoticeAccepted).toBe(true);
  });

  it('listens in the chosen language and stops other audio first', () => {
    const voice = fakeEngine();
    const stopAudio = vi.fn();
    render(<Composer engine={voice.engine} onVoiceInputStart={stopAudio} />);
    fireEvent.click(mic());
    expect(stopAudio).toHaveBeenCalledOnce();
    expect(voice.sessions[0].language).toBe('en-GB');
    expect(screen.getByText('Listening')).toBeInTheDocument();
  });

  it('previews the draft, settled words, and words still being recognized', () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} initial="Quick note:" />);
    fireEvent.click(mic());
    voice.say('the bridge is out', 'we should');
    expect(preview()).toHaveTextContent('Quick note: the bridge is out we should');
    expect(screen.getByText('we should')).toHaveClass('dictation-interim');
    expect(textbox().value).toBe('Quick note:');
  });

  it('sends the draft and the dictation together once the last words settle', async () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    render(<Composer engine={voice.engine} initial="Hello" onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('how are', 'you');
    fireEvent.click(screen.getByRole('button', { name: 'Send message' }));
    expect(voice.sessions[0].stop).toHaveBeenCalled();
    expect(onSend).not.toHaveBeenCalled();
    voice.say('how are you');
    await voice.end();
    expect(onSend).toHaveBeenCalledWith('Hello how are you');
  });

  it('discards the dictation and keeps the draft untouched', () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    render(<Composer engine={voice.engine} initial="Keep me" onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('never mind');
    fireEvent.click(screen.getByRole('button', { name: 'Discard voice message' }));
    expect(voice.sessions[0].abort).toHaveBeenCalled();
    expect(screen.queryByLabelText('Message preview')).not.toBeInTheDocument();
    expect(textbox().value).toBe('Keep me');
    expect(onSend).not.toHaveBeenCalled();
  });

  it('moves the dictation into the message box for editing', async () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    render(<Composer engine={voice.engine} onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('fix this typo');
    fireEvent.click(screen.getByRole('button', { name: 'Edit as text' }));
    await voice.end();
    expect(textbox().value).toBe('fix this typo');
    expect(textbox()).toBeVisible();
    expect(onSend).not.toHaveBeenCalled();
  });

  it('pauses and resumes without losing earlier words', () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} />);
    fireEvent.click(mic());
    voice.say('first thought');
    fireEvent.click(screen.getByRole('button', { name: 'Pause listening' }));
    voice.end();
    expect(screen.getByText('Paused')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Resume listening' }));
    expect(voice.sessions).toHaveLength(2);
    voice.say('second thought');
    expect(preview()).toHaveTextContent('first thought second thought');
  });

  it('discards with Escape and sends with Enter', async () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    render(<Composer engine={voice.engine} onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('drop this');
    fireEvent.keyDown(window, { key: 'Escape' });
    expect(screen.queryByLabelText('Message preview')).not.toBeInTheDocument();

    fireEvent.click(mic());
    voice.say('send this');
    fireEvent.keyDown(document.body, { key: 'Enter' });
    await voice.end();
    expect(onSend).toHaveBeenCalledWith('send this');
  });

  it('lets a focused button handle Enter itself', () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    render(<Composer engine={voice.engine} onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('words');
    fireEvent.keyDown(screen.getByRole('button', { name: 'Edit as text' }), { key: 'Enter' });
    expect(voice.sessions[0].stop).not.toHaveBeenCalled();
  });

  it('keeps the words and explains when listening stops on its own', () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} />);
    fireEvent.click(mic());
    voice.say('partial');
    voice.fail('network');
    expect(screen.getByRole('alert')).toHaveTextContent(/speech service could not be reached/);
    expect(preview()).toHaveTextContent('partial');
    expect(screen.getByRole('button', { name: 'Send message' })).toBeEnabled();
  });

  it('ignores late results from a discarded dictation', () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} />);
    fireEvent.click(mic());
    const stale = voice.sessions[0].handlers;
    fireEvent.click(screen.getByRole('button', { name: 'Discard voice message' }));
    fireEvent.click(mic());
    act(() => stale.onTranscript({ final: 'ghost words', interim: '' }));
    expect(preview()).not.toHaveTextContent('ghost words');
  });

  it('explains instead of listening where voice input is unavailable', () => {
    const voice = fakeEngine('This browser doesn’t offer speech recognition.');
    render(<Composer engine={voice.engine} />);
    const button = screen.getByRole('button', { name: /Voice input unavailable/ });
    expect(button).toHaveAttribute('aria-disabled', 'true');
    fireEvent.click(button);
    expect(screen.getByRole('status')).toHaveTextContent('This browser doesn’t offer speech recognition.');
    expect(voice.sessions).toHaveLength(0);
  });

  it('offers the microphone only when typing is possible', () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} isGenerating />);
    expect(mic()).toBeDisabled();
  });

  it('holds the message in the box when a reply starts before it settles', async () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    const { rerender } = render(<Composer engine={voice.engine} onSend={onSend} />);
    fireEvent.click(mic());
    voice.say('wait for me');
    fireEvent.click(screen.getByRole('button', { name: 'Send message' }));
    rerender(<Composer engine={voice.engine} onSend={onSend} isGenerating />);
    await voice.end();
    expect(onSend).not.toHaveBeenCalled();
    expect(textbox().value).toBe('wait for me');
    expect(screen.getByRole('status')).toHaveTextContent(/Send it when the reply finishes/);
  });

  it('does nothing on Enter while sending is not possible', () => {
    const voice = fakeEngine();
    const onSend = vi.fn();
    const { rerender } = render(<Composer engine={voice.engine} onSend={onSend} />);
    fireEvent.click(mic());
    fireEvent.keyDown(document.body, { key: 'Enter' });
    expect(voice.sessions[0].stop).not.toHaveBeenCalled();
    voice.say('not yet');
    rerender(<Composer engine={voice.engine} onSend={onSend} isGenerating />);
    fireEvent.keyDown(document.body, { key: 'Enter' });
    expect(voice.sessions[0].stop).not.toHaveBeenCalled();
    expect(preview()).toHaveTextContent('not yet');
  });

  it('leaves Escape to whatever else has focus', () => {
    const voice = fakeEngine();
    render(<><input aria-label="Other field" /><Composer engine={voice.engine} /></>);
    fireEvent.click(mic());
    voice.say('keep going');
    fireEvent.keyDown(screen.getByLabelText('Other field'), { key: 'Escape' });
    expect(preview()).toHaveTextContent('keep going');
  });

  it('keeps a dictated message in the box when the send is refused', async () => {
    const voice = fakeEngine();
    render(<Composer engine={voice.engine} onSend={() => {}} />);
    fireEvent.click(mic());
    voice.say('do not lose me');
    fireEvent.click(screen.getByRole('button', { name: 'Send message' }));
    await voice.end();
    expect(textbox().value).toBe('do not lose me');
  });
});
