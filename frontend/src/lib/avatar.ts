/**
 * Marker stored in `character.avatar` when the face image was rendered by the
 * server-side ComfyUI pipeline. It is not a URL: render surfaces treat it as
 * "no image to load" (their normal placeholder fallback), and the character
 * form shows a read-only "generated on server" badge instead of the URL
 * field. The backend writes it in `ComfyUIQueueManager.completeJob`.
 */
export const SERVER_GENERATED_AVATAR = 'server-generated';

export function isServerGeneratedAvatar(value: string | null | undefined): boolean {
  return value === SERVER_GENERATED_AVATAR;
}

/**
 * The avatar value as a renderable image URL, or `undefined` when missing or
 * the server-generated marker (render the normal placeholder instead).
 */
export function displayAvatar(value: string | null | undefined): string | undefined {
  return value && !isServerGeneratedAvatar(value) ? value : undefined;
}
