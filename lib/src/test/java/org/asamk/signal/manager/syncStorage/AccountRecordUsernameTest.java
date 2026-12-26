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
import org.whispersystems.signalservice.api.storage.SignalAccountRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.AccountRecord;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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
            account.setUsername("alice.42");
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
            account.setUsername("alice.42");
            final var previous = getLocalAccountRecord(account);

            account.setUsername(null);

            final var local = getLocalAccountRecord(account);
            assertEquals("", local.getProto().username);
            // Only a record with a new id is uploaded
            assertNotEquals(previous.getId(), local.getId());
        }
    }

    @Test
    void localAccountRecordHasEmptyUsernameWhenDeletedOnOtherDevice() throws Exception {
        try (final var account = createAccount()) {
            account.setUsername("alice.42");
            final var remote = new SignalAccountRecord(StorageId.forAccount(KeyUtils.createRawStorageId()),
                    new AccountRecord.Builder().build());
            try (final var connection = account.getAccountDatabase().getConnection()) {
                new AccountRecordProcessor(account, connection, null, AVATAR_URLS).process(remote);
            }

            assertEquals("", getLocalAccountRecord(account).getProto().username);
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
