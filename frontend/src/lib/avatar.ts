/**
 * Legacy marker stored in `character.avatar` by earlier builds when the face
 * image was rendered by the server-side ComfyUI pipeline. It is not a URL,
 * so render surfaces treat it as "no image to load".
 */
export const SERVER_GENERATED_AVATAR = 'server-generated';

/**
 * Pipeline avatars are /view links into the render host's ComfyUI output
 * directory (`/view?filename=chatllm_*.png`). They are real, loadable image
 * URLs — the frames display them — but the edit form masks them with a
 * read-only "generated on server" badge instead of exposing the internal
 * link.
 */
const PIPELINE_AVATAR_URL = /\/view\?filename=chatllm_[^&]*\.png/;

/**
 * True when the face was rendered by the server-side pipeline: the legacy
 * marker, or a pipeline /view URL. The character form shows the read-only
 * badge for these; user-supplied URLs do not match.
 */
export function isServerGeneratedAvatar(value: string | null | undefined): boolean {
  if (!value) return false;
  return value === SERVER_GENERATED_AVATAR || PIPELINE_AVATAR_URL.test(value);
}

/**
 * The avatar value as a renderable image URL, or `undefined` when missing or
 * the legacy marker (render the normal placeholder instead). Pipeline /view
 * URLs are real images and render as-is.
 */
export function displayAvatar(value: string | null | undefined): string | undefined {
  return value === SERVER_GENERATED_AVATAR ? undefined : value ?? undefined;
}
