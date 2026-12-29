package org.asamk.signal.json;

import com.fasterxml.jackson.databind.JsonNode;

import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.MessageEnvelope;
import org.asamk.signal.manager.api.MessageEnvelope.Sync.DeleteForMe;
import org.asamk.signal.manager.api.RecipientAddress;
import org.asamk.signal.util.Util;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsonSyncMessageTest {

    private static final RecipientAddress ALICE = new RecipientAddress("11111111-1111-4111-8111-111111111111",
            null,
            "+10000000001",
            null);
    private static final RecipientAddress BOB = new RecipientAddress(null,
            "PNI:22222222-2222-4222-8222-222222222222",
            null,
            null);

    @Test
    void includesDeleteForMe() throws Exception {
        final var inGroup = new DeleteForMe.Messages(Optional.of(GroupId.v2(new byte[32])),
                Optional.empty(),
                List.of(new DeleteForMe.Message(ALICE, 1000)));
        final var withAlice = new DeleteForMe.Conversation(Optional.empty(), Optional.of(ALICE), true, List.of());
        final var withBob = new DeleteForMe.Conversation(Optional.empty(),
                Optional.of(BOB),
                false,
                List.of(new DeleteForMe.Message(BOB, 2000)));

        final var json = toJson(Optional.of(new DeleteForMe(List.of(inGroup), List.of(withAlice, withBob))));

        final var expected = """
                             {"deleteForMe": {
                               "messages": [{
                                 "groupId": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                                 "messages": [{
                                   "author": "+10000000001",
                                   "authorNumber": "+10000000001",
                                   "authorUuid": "11111111-1111-4111-8111-111111111111",
                                   "timestamp": 1000
                                 }]
                               }],
                               "conversations": [{
                                 "recipient": "+10000000001",
                                 "number": "+10000000001",
                                 "uuid": "11111111-1111-4111-8111-111111111111",
                                 "isFullDelete": true,
                                 "mostRecentMessages": []
                               }, {
                                 "recipient": "PNI:22222222-2222-4222-8222-222222222222",
                                 "isFullDelete": false,
                                 "mostRecentMessages": [{
                                   "author": "PNI:22222222-2222-4222-8222-222222222222",
                                   "authorNumber": null,
                                   "authorUuid": null,
                                   "timestamp": 2000
                                 }]
                               }]
                             }}
                             """;
        assertEquals(Util.createJsonObjectMapper().readTree(expected).toString(), json.toString());
    }

    @Test
    void omitsAbsentDeleteForMe() {
        assertEquals("{}", toJson(Optional.empty()).toString());
    }

    private JsonNode toJson(final Optional<DeleteForMe> deleteForMe) {
        final var syncMessage = new MessageEnvelope.Sync(Optional.empty(),
                Optional.empty(),
                List.of(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                deleteForMe);
        return Util.createJsonObjectMapper().valueToTree(JsonSyncMessage.from(syncMessage, null));
    }
}
