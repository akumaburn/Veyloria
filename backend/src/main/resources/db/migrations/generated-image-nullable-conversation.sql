-- generated_image rows may exist without a conversation: the auto-queued
-- initial portrait of a freshly saved character is conversation-less.
-- Idempotent: MODIFY to the same definition is a no-op on repeat startups.
ALTER TABLE generated_image MODIFY COLUMN conversationId VARCHAR(36) NULL;
