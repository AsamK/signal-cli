package org.asamk.signal.manager.syncStorage;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.asamk.signal.manager.util.ProfileAvatarUrls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.core.models.ServiceId.ACI;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountRecordUsernameTest {

    private static final ProfileAvatarUrls AVATAR_URLS = new ProfileAvatarUrls("https://cdn.example.org/");

    @TempDir
    Path directory;

    private SignalAccount createAccount() throws Exception {
        return SignalAccount.create(directory.toFile(),
                "account",
                "+12025550123",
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
