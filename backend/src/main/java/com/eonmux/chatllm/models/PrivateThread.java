package com.eonmux.chatllm.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** One player's private conversation with one character, summarised by its latest message. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrivateThread {
    private String characterId;
    private Message lastMessage;
    private int messageCount;
    /** Insertion order of the latest message; clients compare it to what they have read. */
    private Long lastSeq;
}
