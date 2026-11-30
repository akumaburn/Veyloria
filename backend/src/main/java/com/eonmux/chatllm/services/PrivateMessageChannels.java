package com.eonmux.chatllm.services;

/** Event bus addresses for private conversations; each reaches one player only. */
public final class PrivateMessageChannels {

    /** Request address: generate a character's private reply (or opening). */
    public static final String RESPOND = "private.character.respond";

    private PrivateMessageChannels() {}

    /** Streaming frames of one player's private replies in a conversation. */
    public static String stream(String conversationId, String userId) {
        return "conversation:" + conversationId + ":private:" + userId + ":message-stream";
    }
}
