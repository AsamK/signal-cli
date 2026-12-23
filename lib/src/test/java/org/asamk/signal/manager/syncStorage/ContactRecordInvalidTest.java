package org.asamk.signal.manager.syncStorage;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.core.models.ServiceId.ACI;
import org.whispersystems.signalservice.api.storage.SignalContactRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.ContactRecord;

import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContactRecordInvalidTest {

    @TempDir
    Path directory;

    @Test
    void deletedContactPlaceholderIsInvalid() throws Exception {
        try (final var account = SignalAccount.create(directory.toFile(),
                "account",
                "+12025550123",
                ACI.from(UUID.randomUUID()),
                ServiceEnvironment.STAGING,
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.createProfileKey(),
                Settings.DEFAULT); final var connection = account.getAccountDatabase().getConnection()) {
            final var processor = new ContactRecordProcessor(account, connection, null, Set.of());

            assertTrue(processor.isInvalid(contactRecord(ACI.DELETED_CONTACT)));
            assertFalse(processor.isInvalid(contactRecord(ACI.from(UUID.randomUUID()))));
        }
    }

    private static SignalContactRecord contactRecord(final ACI aci) {
        return new SignalContactRecord(StorageId.forContact(KeyUtils.createRawStorageId()),
                new ContactRecord.Builder().aciBinary(aci.toByteString()).build());
    }
}
