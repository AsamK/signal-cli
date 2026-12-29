package org.asamk.signal.manager.syncStorage;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.asamk.signal.manager.util.ProfileAvatarUrls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.signal.core.models.ServiceId.ACI;
import org.whispersystems.signalservice.api.push.UsernameLinkComponents;
import org.whispersystems.signalservice.api.storage.SignalAccountRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.AccountRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import okio.ByteString;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountRecordUsernameTest {

    private static final ProfileAvatarUrls AVATAR_URLS = new ProfileAvatarUrls("https://cdn.example.org/");

    @TempDir
    Path directory;

    private SignalAccount createAccount() throws Exception {
        return createAccount("+12025550123");
    }

    private SignalAccount createAccount(final String number) throws Exception {
        return SignalAccount.create(directory.toFile(),
                "account",
                number,
                ACI.from(UUID.randomUUID()),
                ServiceEnvironment.STAGING,
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.createProfileKey(),
                Settings.DEFAULT);
    }

    @Test
    void localAccountRecordUsesSelfRecipientUsername() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", null);
            try (final var connection = account.getAccountDatabase().getConnection()) {
                final var self = account.getRecipientStore().getRecipient(connection, account.getSelfRecipientId());
                assertEquals("alice.42", self.getAddress().username().orElseThrow());

                final var processor = new AccountRecordProcessor(account, connection, null, AVATAR_URLS);
                final var local = processor.getMatching(null).orElseThrow();

                assertEquals("alice.42", local.getProto().username);
            }
        }
    }

    @Test
    void localAccountRecordHasEmptyUsernameWhenUnset() throws Exception {
        try (final var account = createAccount()) {
            try (final var connection = account.getAccountDatabase().getConnection()) {
                final var processor = new AccountRecordProcessor(account, connection, null, AVATAR_URLS);
                final var local = processor.getMatching(null).orElseThrow();

                assertEquals("", local.getProto().username);
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "+12025550123")
    void localAccountRecordHasEmptyUsernameWhenDeleted(final String number) throws Exception {
        try (final var account = createAccount(number)) {
            account.setUsernameAndLink("alice.42", null);
            final var previous = getLocalAccountRecord(account);

            account.setUsernameAndLink(null, null);

            final var local = getLocalAccountRecord(account);
            assertEquals("", local.getProto().username);
            // Only a record with a new id is uploaded
            assertNotEquals(previous.getId(), local.getId());
        }
    }

    @Test
    void localAccountRecordHasEmptyUsernameWhenDeletedOnOtherDevice() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", null);
            final var remote = new SignalAccountRecord(StorageId.forAccount(KeyUtils.createRawStorageId()),
                    new AccountRecord.Builder().build());
            try (final var connection = account.getAccountDatabase().getConnection()) {
                new AccountRecordProcessor(account, connection, null, AVATAR_URLS).process(remote);
            }

            assertEquals("", getLocalAccountRecord(account).getProto().username);
        }
    }

    @Test
    void localAccountRecordHasNoUsernameLinkWhenDeleted() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", null);
            account.setUsernameLink(new UsernameLinkComponents(new byte[32], UUID.randomUUID()));
            final var previous = getLocalAccountRecord(account);
            assertNotNull(previous.getProto().usernameLink);
            // The next record is based on the last synced one
            try (final var connection = account.getAccountDatabase().getConnection()) {
                account.getRecipientStore()
                        .storeStorageRecord(connection,
                                account.getSelfRecipientId(),
                                previous.getId(),
                                previous.getProto().encode());
            }

            account.setUsernameAndLink(null, null);

            assertNull(getLocalAccountRecord(account).getProto().usernameLink);
        }
    }

    @Test
    void usernameLinkIsRemovedWhenUsernameIsDeletedOnOtherDevice() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", new UsernameLinkComponents(new byte[32], UUID.randomUUID()));

            processRemoteRecord(account, new AccountRecord.Builder().build());

            assertNull(account.getUsernameLink());
            assertNull(getLocalAccountRecord(account).getProto().usernameLink);
        }
    }

    @Test
    void relinkingRemovesUsernameAndLink() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", new UsernameLinkComponents(new byte[32], UUID.randomUUID()));

            account.setProvisioningData(account.getNumber(),
                    account.getAci(),
                    account.getPni(),
                    "password",
                    new byte[]{1},
                    account.getAciIdentityKeyPair(),
                    account.getPniIdentityKeyPair(),
                    account.getProfileKey(),
                    null,
                    null,
                    null);

            assertNull(account.getUsername());
            assertNull(account.getUsernameLink());
            final var local = getLocalAccountRecord(account).getProto();
            assertEquals("", local.username);
            assertNull(local.usernameLink);
        }
    }

    @Test
    void usernameLinkIsKeptWhenMissingInRemoteRecord() throws Exception {
        try (final var account = createAccount()) {
            account.setUsernameAndLink("alice.42", null);
            final var link = new UsernameLinkComponents(new byte[32], UUID.randomUUID());
            account.setUsernameLink(link);

            processRemoteRecord(account, new AccountRecord.Builder().username("bob.11").build());

            assertEquals("bob.11", account.getUsername());
            assertEquals(link, account.getUsernameLink());
        }
    }

    @Test
    void malformedRemoteUsernameLinkIsIgnored() throws Exception {
        try (final var account = createAccount()) {
            final var link = new AccountRecord.UsernameLink.Builder().entropy(ByteString.of(new byte[32]))
                    .serverId(ByteString.of(new byte[3]))
                    .build();

            processRemoteRecord(account, new AccountRecord.Builder().username("alice.42").usernameLink(link).build());

            assertEquals("alice.42", account.getUsername());
            assertNull(account.getUsernameLink());
        }
    }

    @Test
    void outdatedSelfAddressKeepsUsername() throws Exception {
        try (final var account = createAccount()) {
            final var outdatedAddress = account.getSelfRecipientAddress();
            account.setUsernameAndLink("alice.42", null);

            account.getRecipientTrustedResolver().resolveSelfRecipientTrusted(outdatedAddress);

            assertEquals("alice.42", getLocalAccountRecord(account).getProto().username);
        }
    }

    @Test
    void accountFileIsSavedBeforeSelfRecipientIsUpdated() throws Exception {
        try (final var account = createAccount()) {
            // Simulates an interruption while updating the self recipient
            account.getAccountDatabase().close();

            final var serverId = UUID.randomUUID();
            assertThrows(RuntimeException.class,
                    () -> account.setUsernameAndLink("alice.42", new UsernameLinkComponents(new byte[32], serverId)));

            final var accountFile = Files.readString(directory.resolve("account"));
            assertTrue(accountFile.contains("alice.42"));
            assertTrue(accountFile.contains(serverId.toString()));
        }
    }

    private static void processRemoteRecord(
            final SignalAccount account,
            final AccountRecord remote
    ) throws Exception {
        try (final var connection = account.getAccountDatabase().getConnection()) {
            new AccountRecordProcessor(account, connection, null, AVATAR_URLS).process(new SignalAccountRecord(StorageId.forAccount(
                    KeyUtils.createRawStorageId()), remote));
        }
    }

    private static SignalAccountRecord getLocalAccountRecord(final SignalAccount account) throws Exception {
        try (final var connection = account.getAccountDatabase().getConnection()) {
            return new AccountRecordProcessor(account, connection, null, AVATAR_URLS).getMatching(null).orElseThrow();
        }
    }

    @Test
    void setUsernameUsesExistingTransaction() throws Exception {
        try (final var account = createAccount();
             final var connection = account.getAccountDatabase().getConnection()) {
            connection.setAutoCommit(false);

            account.setUsername("alice.42", connection);

            final var self = account.getRecipientStore().getRecipient(connection, account.getSelfRecipientId());
            assertEquals("alice.42", self.getAddress().username().orElseThrow());
            connection.commit();
        }
    }
}
