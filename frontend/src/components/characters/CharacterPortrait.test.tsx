import { render, screen } from '@testing-library/react';
import { beforeEach, expect, it, vi } from 'vitest';
import type { Character } from '@/graphql/types';
import { CharacterPortrait } from './CharacterPortrait';

type Image = { imageId: string; status: string; filePath?: string | null };

const mocks = vi.hoisted(() => ({
  images: [] as Image[],
  refetch: vi.fn(),
}));

vi.mock('@/hooks/useRoleplay', () => ({
  useGeneratedImages: () => ({ images: mocks.images, refetch: mocks.refetch }),
  useGenerateImage: () => ({ generateImage: vi.fn(), loading: false }),
  useImageGenerated: () => ({ image: null }),
}));

const GENERATOR_PORTRAIT = 'http://render.test:8188/view?filename=chatllm_portrait_00068_.png&subfolder=&type=output';

const character = (avatar?: string) => ({ id: 'silas', name: 'Professor Silas Vane', avatar }) as Character;
const portrait = () => screen.queryByRole('img', { name: 'Professor Silas Vane portrait' });

beforeEach(() => {
  mocks.images = [];
  mocks.refetch = vi.fn();
});

it('shows a portrait made by the character generator, outside any story', () => {
  render(<CharacterPortrait character={character(GENERATOR_PORTRAIT)} conversationId="academy" />);
  expect(portrait()).toHaveAttribute('src', GENERATOR_PORTRAIT);
  expect(screen.getByRole('button', { name: 'Regenerate' })).toBeInTheDocument();
});

it('shows the current portrait when the card is opened outside a story', () => {
  render(<CharacterPortrait character={character(GENERATOR_PORTRAIT)} />);
  expect(portrait()).toHaveAttribute('src', GENERATOR_PORTRAIT);
});

it('prefers a render this story just completed', () => {
  mocks.images = [{ imageId: 'new', status: 'complete', filePath: 'http://render.test/new.png' }];
  render(<CharacterPortrait character={character(GENERATOR_PORTRAIT)} conversationId="academy" />);
  expect(portrait()).toHaveAttribute('src', 'http://render.test/new.png');
});

it('shows progress while a new portrait renders', () => {
  mocks.images = [{ imageId: 'job', status: 'queued' }];
  render(<CharacterPortrait character={character(GENERATOR_PORTRAIT)} conversationId="academy" />);
  expect(portrait()).not.toBeInTheDocument();
  expect(screen.getByText(/Rendering portrait/)).toBeInTheDocument();
});

it('keeps the earlier portrait and explains when a new render failed', () => {
  mocks.images = [{ imageId: 'job', status: 'failed' }];
  render(<CharacterPortrait character={character(GENERATOR_PORTRAIT)} conversationId="academy" />);
  expect(portrait()).toHaveAttribute('src', GENERATOR_PORTRAIT);
  expect(screen.getByRole('alert')).toHaveTextContent(/previous portrait/);
});

it('offers to generate when there is no portrait at all', () => {
  render(<CharacterPortrait character={character()} conversationId="academy" />);
  expect(portrait()).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Generate' })).toBeInTheDocument();
});
