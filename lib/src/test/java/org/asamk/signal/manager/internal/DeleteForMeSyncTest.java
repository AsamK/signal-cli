package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.MessageEnvelope;
import org.asamk.signal.manager.api.MessageEnvelope.Sync.DeleteForMe;
import org.asamk.signal.manager.api.ReceiveConfig;
import org.asamk.signal.manager.api.RecipientAddress;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.config.ServiceConfig;
import org.asamk.signal.manager.helper.Context;
import org.asamk.signal.manager.helper.IncomingMessageHandler;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.core.models.ServiceId.ACI;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SessionBuilder;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.whispersystems.signalservice.api.account.PreKeyCollection;
import org.whispersystems.signalservice.api.crypto.ContentHint;
import org.whispersystems.signalservice.api.crypto.EnvelopeContent;
import org.whispersystems.signalservice.api.crypto.SignalServiceCipher;
import org.whispersystems.signalservice.api.messages.SignalServiceEnvelope;
import org.whispersystems.signalservice.api.push.ServiceIdType;
import org.whispersystems.signalservice.api.push.SignalServiceAddress;
import org.whispersystems.signalservice.internal.push.AddressableMessage;
import org.whispersystems.signalservice.internal.push.Content;
import org.whispersystems.signalservice.internal.push.ConversationIdentifier;
import org.whispersystems.signalservice.internal.push.Envelope;
import org.whispersystems.signalservice.internal.push.SyncMessage;
import org.whispersystems.signalservice.internal.push.SyncMessage.DeleteForMe.AttachmentDelete;
import org.whispersystems.signalservice.internal.push.SyncMessage.DeleteForMe.ConversationDelete;
import org.whispersystems.signalservice.internal.push.SyncMessage.DeleteForMe.LocalOnlyConversationDelete;
import org.whispersystems.signalservice.internal.push.SyncMessage.DeleteForMe.MessageDeletes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;

import okio.ByteString;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Another device encrypts the sync messages, and the account under test decrypts and handles them.
 */
class DeleteForMeSyncTest {

    private static final ACI SELF = ACI.parseOrThrow("11111111-1111-4111-8111-111111111111");
    private static final ACI OTHER = ACI.parseOrThrow("22222222-2222-4222-8222-222222222222");

    @TempDir
    Path directory;

    private SignalAccount account;
    private PreKeyCollection accountPreKeys;
    private SignalAccount primary;

    @BeforeEach
    void setUp() throws Exception {
        final var identity = KeyUtils.generateIdentityKeyPair();
        account = createAccount("linked", SELF, identity);
        accountPreKeys = finishLinking(account, 2);
        primary = createAccount("primary", SELF, identity);
        finishLinking(primary, 1);
    }

    @AfterEach
    void tearDown() {
        account.close();
        primary.close();
    }

    @Test
    void passesOnDeletedMessages() throws Exception {
        final var groupId = new byte[32];
        final var group = new ConversationIdentifier.Builder().threadGroupId(ByteString.of(groupId)).build();
        final var withPerson = new MessageDeletes.Builder().conversation(conversation(OTHER))
                .messages(List.of(message(OTHER, 1000), message(SELF, 2000)))
                .build();
        final var inGroup = new MessageDeletes.Builder().conversation(group)
                .messages(List.of(message(OTHER, 3000), message(ACI.UNKNOWN, 4000)))
                .build();

        final var sync = receiveSync(new SyncMessage.DeleteForMe.Builder().messageDeletes(List.of(withPerson, inGroup))
                .build());

        final var expectedWithPerson = new DeleteForMe.Messages(Optional.empty(),
                Optional.of(address(OTHER)),
                List.of(new DeleteForMe.Message(address(OTHER), 1000), new DeleteForMe.Message(address(SELF), 2000)));
        final var expectedInGroup = new DeleteForMe.Messages(Optional.of(GroupId.v2(groupId)),
                Optional.empty(),
                List.of(new DeleteForMe.Message(address(OTHER), 3000)));
        assertEquals(Optional.of(new DeleteForMe(List.of(expectedWithPerson, expectedInGroup), List.of())),
                sync.deleteForMe());
    }

    @Test
    void passesOnDeletedConversations() throws Exception {
        final var full = new ConversationDelete.Builder().conversation(conversation(OTHER))
                .isFullDelete(true)
                .mostRecentMessages(List.of(message(OTHER, 1000)))
                .build();
        final var partial = full.newBuilder().isFullDelete(false).build();
        final var unknown = full.newBuilder().conversation(conversation(ACI.UNKNOWN)).build();
        final var number = new ConversationIdentifier.Builder().threadE164("+10000000003").build();
        final var localOnly = new LocalOnlyConversationDelete.Builder().conversation(number).build();

        final var sync = receiveSync(new SyncMessage.DeleteForMe.Builder().conversationDeletes(List.of(full,
                partial,
                unknown)).localOnlyConversationDeletes(List.of(localOnly)).build());

        final var person = Optional.of(address(OTHER));
        final var mostRecent = List.of(new DeleteForMe.Message(address(OTHER), 1000));
        assertEquals(Optional.of(new DeleteForMe(List.of(),
                List.of(new DeleteForMe.Conversation(Optional.empty(), person, true, mostRecent),
                        new DeleteForMe.Conversation(Optional.empty(), person, false, mostRecent),
                        new DeleteForMe.Conversation(Optional.empty(),
                                Optional.of(new RecipientAddress("+10000000003")),
                                true,
                                List.of())))), sync.deleteForMe());
    }

    @Test
    void omitsDeleteForMeWithOnlyAttachments() throws Exception {
        final var attachment = new AttachmentDelete.Builder().conversation(conversation(OTHER))
                .targetMessage(message(OTHER, 1000))
                .build();

        final var sync = receiveSync(new SyncMessage.DeleteForMe.Builder().attachmentDeletes(List.of(attachment))
                .build());

        assertEquals(Optional.empty(), sync.deleteForMe());
    }

    @Test
    void ignoresDeleteForMeFromOtherAccounts() throws Exception {
        final var deletes = new MessageDeletes.Builder().conversation(conversation(OTHER))
                .messages(List.of(message(SELF, 2000)))
                .build();
        final var deleteForMe = new SyncMessage.DeleteForMe.Builder().messageDeletes(List.of(deletes)).build();

        try (final var other = createAccount("other", OTHER, KeyUtils.generateIdentityKeyPair())) {
            finishLinking(other, 1);
            assertEquals(List.of(), receive(other, deleteForMe));
        }
    }

    private SignalAccount createAccount(
            final String name,
            final ACI aci,
            final IdentityKeyPair identity
    ) throws Exception {
        final var account = SignalAccount.createLinkedAccount(directory.toFile(),
                name,
                ServiceEnvironment.STAGING,
                Settings.DEFAULT);
        account.setProvisioningData(null,
                aci,
                null,
                "test-password",
                new byte[]{1},
                identity,
                null,
                KeyUtils.createProfileKey(),
                null,
                new byte[32],
                null);
        return account;
    }

    private static PreKeyCollection finishLinking(final SignalAccount account, final int deviceId) {
        final var preKeys = KeyUtils.generatePreKeysForType(account.getAccountData(ServiceIdType.ACI));
        account.finishLinking(deviceId, preKeys, null);
        return preKeys;
    }

    private MessageEnvelope.Sync receiveSync(final SyncMessage.DeleteForMe deleteForMe) throws Exception {
        final var envelopes = receive(primary, deleteForMe);
        assertEquals(1, envelopes.size());
        return envelopes.getFirst().sync().orElseThrow();
    }

    private List<MessageEnvelope> receive(
            final SignalAccount sender,
            final SyncMessage.DeleteForMe deleteForMe
    ) throws Exception {
        final var envelope = encrypt(sender,
                new Content.Builder().syncMessage(new SyncMessage.Builder().deleteForMe(deleteForMe).build()).build());
        final var envelopes = new ArrayList<MessageEnvelope>();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var userAgent = "signal-cli-test";
            final var environment = ServiceConfig.getServiceEnvironmentConfig(ServiceEnvironment.STAGING, userAgent);
            final var dependencies = new SignalDependencies(environment,
                    userAgent,
                    account.getCredentialsProvider(),
                    account.getSignalServiceDataStore(),
                    account.getDeviceId(),
                    executor,
                    new ReentrantSignalSessionLock());
            final var context = new Context(account, null, dependencies, null, null, null);
            new IncomingMessageHandler(context).handleEnvelope(envelope,
                    new ReceiveConfig(true, true, true, true, false),
                    (e, exception) -> envelopes.add(e));
        }
        return envelopes;
    }

    private SignalServiceEnvelope encrypt(final SignalAccount sender, final Content content) throws Exception {
        final var senderAddress = new SignalProtocolAddress(sender.getAci().toString(), sender.getDeviceId());
        final var recipientAddress = new SignalProtocolAddress(SELF.toString(), account.getDeviceId());
        final var senderStore = sender.getSignalServiceDataStore().aci();
        final var signedPreKey = accountPreKeys.getSignedPreKey();
        final var kyberPreKey = accountPreKeys.getLastResortKyberPreKey();
        final var registrationId = account.getAccountData(ServiceIdType.ACI).getLocalRegistrationId();
        new SessionBuilder(senderStore, recipientAddress, senderAddress).process(new PreKeyBundle(registrationId,
                account.getDeviceId(),
                PreKeyBundle.NULL_PRE_KEY_ID,
                null,
                signedPreKey.getId(),
                signedPreKey.getKeyPair().getPublicKey(),
                signedPreKey.getSignature(),
                accountPreKeys.getIdentityKey(),
                kyberPreKey.getId(),
                kyberPreKey.getKeyPair().getPublicKey(),
                kyberPreKey.getSignature()));
        final var message = new SignalServiceCipher(new SignalServiceAddress(sender.getAci()),
                sender.getDeviceId(),
                senderStore,
                new ReentrantSignalSessionLock(),
                null).encrypt(recipientAddress, null, EnvelopeContent.encrypted(content, ContentHint.RESENDABLE));
        return new SignalServiceEnvelope(new Envelope.Builder().type(Envelope.Type.fromValue(message.getType()))
                .sourceServiceId(sender.getAci().toString())
                .sourceDeviceId(sender.getDeviceId())
                .destinationServiceId(SELF.toString())
                .clientTimestamp(5000L)
                .serverTimestamp(5000L)
                .content(ByteString.decodeBase64(message.getContent()))
                .build(), 5000);
    }

    private static ConversationIdentifier conversation(final ACI person) {
        return new ConversationIdentifier.Builder().threadServiceIdBinary(person.toByteString()).build();
    }

    private static AddressableMessage message(final ACI author, final long timestamp) {
        return new AddressableMessage.Builder().authorServiceIdBinary(author.toByteString())
                .sentTimestamp(timestamp)
                .build();
    }

    private static RecipientAddress address(final ACI aci) {
        return new RecipientAddress(aci.toString(), null, null, null);
    }
}
