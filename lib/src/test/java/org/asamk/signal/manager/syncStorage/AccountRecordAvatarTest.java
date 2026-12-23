package org.asamk.signal.manager.syncStorage;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.Profile;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.asamk.signal.manager.util.ProfileAvatarUrls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.core.models.ServiceId.ACI;
import org.whispersystems.signalservice.api.storage.SignalAccountRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.AccountRecord;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountRecordAvatarTest {

    private static final String BASE_URL = "https://cdn.example.org/";
    private static final String OTHER_CDN_URL = "https://cdn3.example.org/profiles/other";

    @TempDir
    Path directory;

    @Test
    void localRecordContainsUrlAndLegacyPath() throws Exception {
        assertAvatar(localRecord("profiles/local"), BASE_URL + "profiles/local", "profiles/local");
    }

    @Test
    void localRecordOmitsLegacyPathForOtherCdn() throws Exception {
        assertAvatar(localRecord(OTHER_CDN_URL), OTHER_CDN_URL, "");
    }

    @Test
    void localRecordWithoutAvatar() throws Exception {
        assertAvatar(localRecord(null), "", "");
    }

    @Test
    void mergeUsesRemoteUrl() throws Exception {
        assertAvatar(merge(OTHER_CDN_URL, ""), OTHER_CDN_URL, "");
    }

    @Test
    void mergeReplacesStaleRemoteUrl() throws Exception {
        assertAvatar(merge(BASE_URL + "profiles/stale", "profiles/new"), BASE_URL + "profiles/new", "profiles/new");
    }

    @Test
    void mergeKeepsLocalAvatarIfRemoteIsEmpty() throws Exception {
        assertAvatar(merge("", ""), BASE_URL + "profiles/local", "profiles/local");
    }

    private static void assertAvatar(AccountRecord record, String url, String legacyPath) {
        assertEquals(url, record.avatarUrl);
        assertEquals(legacyPath, record.avatarUrlPath);
    }

    private AccountRecord localRecord(String storedAvatar) throws Exception {
        return process(storedAvatar, null);
    }

    private AccountRecord merge(String remoteUrl, String remotePath) throws Exception {
        return process("profiles/local",
                new AccountRecord.Builder().avatarUrl(remoteUrl).avatarUrlPath(remotePath).build());
    }

    private AccountRecord process(String storedAvatar, AccountRecord remote) throws Exception {
        try (final var account = SignalAccount.create(directory.toFile(),
                "account",
                "+12025550123",
                ACI.from(UUID.randomUUID()),
                ServiceEnvironment.STAGING,
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.generateIdentityKeyPair(),
                KeyUtils.createProfileKey(),
                Settings.DEFAULT)) {
            account.getProfileStore()
                    .storeProfile(account.getSelfRecipientId(),
                            Profile.newBuilder().withAvatarUrlPath(storedAvatar).build());
            try (final var connection = account.getAccountDatabase().getConnection()) {
                final var processor = new AccountRecordProcessor(account,
                        connection,
                        null,
                        new ProfileAvatarUrls(BASE_URL));
                final var local = processor.getMatching(null).orElseThrow();
                if (remote == null) {
                    return local.getProto();
                }
                final var remoteRecord = new SignalAccountRecord(StorageId.forAccount(KeyUtils.createRawStorageId()),
                        remote);
                return processor.merge(remoteRecord, local).getProto();
            }
        }
    }
}
