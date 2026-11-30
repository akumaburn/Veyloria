package com.eonmux.chatllm.models.inputs;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.eclipse.microprofile.graphql.Name;

/** A private message from the caller to one character in a group conversation. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Name("SendPrivateMessageInput")
public class SendPrivateMessageInput {
    private String conversationId;
    private String characterId;
    private String content;
}
