package org.asamk.signal.json;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.MessageEnvelope;
import org.asamk.signal.manager.api.RecipientAddress;

import java.util.List;
import java.util.UUID;

import io.micronaut.jsonschema.JsonSchema;

@JsonSchema(title = "SyncDeleteForMe")
record JsonSyncDeleteForMe(List<Messages> messages, List<Conversation> conversations) {

    static JsonSyncDeleteForMe from(MessageEnvelope.Sync.DeleteForMe deleteForMe) {
        return new JsonSyncDeleteForMe(deleteForMe.messages().stream().map(Messages::from).toList(),
                deleteForMe.conversations().stream().map(Conversation::from).toList());
    }

    public record Message(@Deprecated String author, String authorNumber, String authorUuid, long timestamp) {

        static Message from(MessageEnvelope.Sync.DeleteForMe.Message message) {
            final var author = message.author();
            return new Message(author.getLegacyIdentifier(),
                    author.number().orElse(null),
                    author.uuid().map(UUID::toString).orElse(null),
                    message.timestamp());
        }
    }

    public record Messages(
            @JsonInclude(JsonInclude.Include.NON_NULL) String groupId,
            @Deprecated @JsonInclude(JsonInclude.Include.NON_NULL) String recipient,
            @JsonInclude(JsonInclude.Include.NON_NULL) String number,
            @JsonInclude(JsonInclude.Include.NON_NULL) String uuid,
            List<Message> messages
    ) {

        static Messages from(MessageEnvelope.Sync.DeleteForMe.Messages messages) {
            return new Messages(messages.groupId().map(GroupId::toBase64).orElse(null),
                    messages.person().map(RecipientAddress::getLegacyIdentifier).orElse(null),
                    messages.person().flatMap(RecipientAddress::number).orElse(null),
                    messages.person().flatMap(RecipientAddress::uuid).map(UUID::toString).orElse(null),
                    messages.messages().stream().map(Message::from).toList());
        }
    }

    public record Conversation(
            @JsonInclude(JsonInclude.Include.NON_NULL) String groupId,
            @Deprecated @JsonInclude(JsonInclude.Include.NON_NULL) String recipient,
            @JsonInclude(JsonInclude.Include.NON_NULL) String number,
            @JsonInclude(JsonInclude.Include.NON_NULL) String uuid,
            boolean isFullDelete,
            List<Message> mostRecentMessages
    ) {

        static Conversation from(MessageEnvelope.Sync.DeleteForMe.Conversation conversation) {
            return new Conversation(conversation.groupId().map(GroupId::toBase64).orElse(null),
                    conversation.person().map(RecipientAddress::getLegacyIdentifier).orElse(null),
                    conversation.person().flatMap(RecipientAddress::number).orElse(null),
                    conversation.person().flatMap(RecipientAddress::uuid).map(UUID::toString).orElse(null),
                    conversation.isFullDelete(),
                    conversation.mostRecentMessages().stream().map(Message::from).toList());
        }
    }
}
