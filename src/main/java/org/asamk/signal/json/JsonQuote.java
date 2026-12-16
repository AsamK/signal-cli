package org.asamk.signal.json;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.asamk.signal.manager.api.MessageEnvelope;

import java.util.List;
import java.util.UUID;

import io.micronaut.jsonschema.JsonSchema;

@JsonSchema(title = "Quote")
public record JsonQuote(
        long id,
        @Deprecated String author,
        String authorNumber,
        String authorUuid,
        String text,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<JsonMention> mentions,
        List<JsonQuotedAttachment> attachments,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<JsonTextStyle> textStyles,
        @JsonInclude(JsonInclude.Include.NON_NULL) String groupId
) {

    static JsonQuote from(MessageEnvelope.Data.Quote quote) {
        final var id = quote.id();
        final var address = quote.author();
        final var author = address.getLegacyIdentifier();
        final var authorNumber = address.number().orElse(null);
        final var authorUuid = address.uuid().map(UUID::toString).orElse(null);
        final var text = quote.text().orElse(null);

        final var mentions = !quote.mentions().isEmpty()
                ? quote.mentions().stream().map(JsonMention::from).toList()
                : null;

        final var attachments = !quote.attachments().isEmpty() ? quote.attachments()
                .stream()
                .map(JsonQuotedAttachment::from)
                .toList() : List.<JsonQuotedAttachment>of();

        final var textStyles = !quote.textStyles().isEmpty() ? quote.textStyles()
                .stream()
                .map(JsonTextStyle::from)
                .toList() : null;

        final var groupId = quote.groupId().map(groupIdValue -> groupIdValue.toBase64()).orElse(null);

        return new JsonQuote(id, author, authorNumber, authorUuid, text, mentions, attachments, textStyles, groupId);
    }
}
