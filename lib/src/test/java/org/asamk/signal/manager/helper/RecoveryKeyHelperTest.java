package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.NotPrimaryDeviceException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException.Phase;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.api.UnsupportedRecoveryKeyRotationException;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore.Stage;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.util.KeyUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.signal.core.models.AccountEntropyPool;
import org.signal.core.models.ServiceId.ACI;
import org.signal.libsignal.net.LinkedDevice;
import org.signal.libsignal.net.RequestResult;
import org.whispersystems.signalservice.api.messages.multidevice.DeviceInfo;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.asamk.signal.manager.util.Utils.handleResponseExceptionSuspend;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecoveryKeyHelperTest {

    @TempDir
    Path directory;

    @Test
    void rotatesInOrderWithoutReplacingIdentityOrProfileKey() throws Exception {
        final var operationId = UUID.randomUUID();
        try (final var account = createAccount()) {
            final var old = account.getAccountEntropyPool().getValue();
            final var identity = account.getAciIdentityKeyPair().serialize();
            final var profile = account.getProfileKey().serialize();
            final var backend = new Backend(account);
            final var key = new RecoveryKeyHelper(account, backend).rotate(operationId);
            assertNotEquals(old, key);
            assertEquals(key, account.getAccountEntropyPool().getValue());
            assertEquals(List.of("check", "prepare", "server", "storage"), backend.calls);
            assertEquals(Stage.COMPLETE, journal(account).stage());
            assertNull(journal(account).previousEntropyPool());
            assertArrayEquals(identity, account.getAciIdentityKeyPair().serialize());
            assertArrayEquals(profile, account.getProfileKey().serialize());
        }
    }

    @Test
    void storageReadFailureKeepsOldActiveKeyAndTheSamePreparedCandidate() throws Exception {
        final var operationId = UUID.randomUUID();
        try (final var account = createAccount()) {
            final var old = account.getAccountEntropyPool().getValue();
            final var backend = new Backend(account);
            backend.failure = "prepare";
            assertThrows(IOException.class, () -> new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(old, account.getAccountEntropyPool().getValue());
            assertEquals(Stage.PREPARED, journal(account).stage());
            final var candidate = journal(account).nextEntropyPool();
            backend.failure = null;
            assertEquals(candidate, new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of(candidate), backend.submittedKeys);
        }
    }

    @Test
    void serverTimeoutSurvivesReloadAndRetriesExactlyTheSameRecoveryPassword() throws Exception {
        final var operationId = UUID.randomUUID();
        String candidate;
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            backend.failure = "server";
            assertThrows(IOException.class, () -> new RecoveryKeyHelper(account, backend).rotate(operationId));
            candidate = journal(account).nextEntropyPool();
            assertEquals(Stage.ACTIVE, journal(account).stage());
            assertEquals(candidate, account.getAccountEntropyPool().getValue());
            assertEquals(List.of(candidate), backend.submittedKeys);
        }
        try (final var account = reload()) {
            final var backend = new Backend(account);
            assertEquals(candidate, new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of("check", "server", "storage"), backend.calls);
            assertEquals(List.of(candidate), backend.submittedKeys);
        }
    }

    @Test
    void failedStorageMigrationIsNotReportedAsCompleteAndDoesNotRepeatServerChange() throws Exception {
        final var operationId = UUID.randomUUID();
        String candidate;
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            backend.failure = "storage";
            assertThrows(IOException.class, () -> new RecoveryKeyHelper(account, backend).rotate(operationId));
            candidate = journal(account).nextEntropyPool();
            assertEquals(Stage.SERVER_UPDATED, journal(account).stage());
        }
        try (final var account = reload()) {
            final var backend = new Backend(account);
            assertEquals(candidate, new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of("check", "storage"), backend.calls);
            assertEquals(List.of(), backend.submittedKeys);
        }
    }

    @Test
    void lostSuccessResponseCanBeReadAgainWithoutAnyNetworkOperation() throws Exception {
        final var operationId = UUID.randomUUID();
        String key;
        try (final var account = createAccount()) {
            key = new RecoveryKeyHelper(account, new Backend(account)).rotate(operationId);
        }
        try (final var account = reload()) {
            final var backend = new Backend(account);
            assertEquals(key, new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of(), backend.calls);
        }
    }

    @Test
    void localSaveFailureDoesNotCallTheServer() throws Exception {
        try (final var account = createAccount()) {
            final var old = account.getAccountEntropyPool().getValue();
            final var channel = SignalAccount.class.getDeclaredField("fileChannel");
            channel.setAccessible(true);
            ((FileChannel) channel.get(account)).close();
            final var backend = new Backend(account);
            assertThrows(IOException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(old, account.getAccountEntropyPool().getValue());
            assertEquals(Stage.PREPARED, journal(account).stage());
            assertEquals(account.getRecoveryKeyRotationSnapshot(), journal(account).accountSnapshot());
            assertEquals(List.of("check", "prepare"), backend.calls);
        }
    }

    @Test
    void pinsAndCachedLinkedDevicesAreRejectedBeforePreparingAnyKey() throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            account.setRegistrationLockPin("synthetic-pin");
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            account.setRegistrationLockPin(null);
            account.setMultiDevice(true);
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(List.of(), backend.calls);
            assertNull(journal(account));
        }
    }

    @Test
    void serverSideUnsupportedStateFailsClosedWithoutPreparingAnyKey() throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            backend.unsupported = true;
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertNull(journal(account));
        }
    }

    @Test
    void aDifferentOperationCannotReplaceAnUnfinishedRotation() throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            backend.failure = "server";
            assertThrows(IOException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            final var candidate = journal(account).nextEntropyPool();
            assertThrows(IOException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(candidate, journal(account).nextEntropyPool());
            assertEquals(1, backend.submittedKeys.size());
        }
    }

    @Test
    void remoteDeviceCheckRequiresExactlyTheExpectedPrimary() throws Exception {
        final var primary = new LinkedDevice(1, new byte[0], Instant.EPOCH, 1, new byte[0]);
        final var linked = new LinkedDevice(2, new byte[0], Instant.EPOCH, 1, new byte[0]);
        RecoveryKeyHelper.requireSinglePrimaryDevice(List.of(primary), 1);
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(null, 1));
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(List.of(), 1));
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(List.of(linked), 1));
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(List.of(primary, linked), 1));
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(Arrays.asList((LinkedDevice) null), 1));
    }

    @Test
    void deviceValidationAcceptsTheActualSdkDto() throws Exception {
        final var device = new LinkedDevice(1, new byte[0], Instant.EPOCH, 1, new byte[0]);
        final List<LinkedDevice> devices = handleResponseExceptionSuspend(
                continuation -> new RequestResult.Success<>(List.of(device)));
        final var validator = RecoveryKeyHelper.class.getDeclaredMethod(
                "requireSinglePrimaryDevice", List.class, int.class);
        validator.setAccessible(true);
        assertDoesNotThrow(() -> validator.invoke(null, devices, 1));
    }

    @Test
    void legacyDeviceDtoIsRejectedInsteadOfCastingOrAcceptingIt() {
        final var legacy = new DeviceInfo(1, "primary", 1, 1, null);
        assertThrows(UnsupportedRecoveryKeyRotationException.class,
                () -> RecoveryKeyHelper.requireSinglePrimaryDevice(List.of(legacy), 1));
    }

    @Test
    void numberedUnregisteredAndSecondaryAccountsCannotStartARotation() throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            account.setNumber("+12025550123");
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            account.setNumber(null);
            account.setRegistered(false);
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            account.setRegistered(true);
            final var deviceId = SignalAccount.class.getDeclaredField("deviceId");
            deviceId.setAccessible(true);
            deviceId.setInt(account, 2);
            assertThrows(NotPrimaryDeviceException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(List.of(), backend.calls);
            assertNull(journal(account));
        }
    }

    @Test
    void recoveryPasswordPreservesNumberedPinAndLinkedAccountBehavior() throws Exception {
        try (final var account = createAccount()) {
            final var expected = account.getAccountEntropyPool().deriveMasterKey().deriveRegistrationRecoveryPassword();
            assertEquals(expected, account.getRecoveryPassword());
            account.setNumber("+12025550123");
            assertNull(account.getRecoveryPassword());
            account.setRegistrationLockPin("synthetic-pin");
            assertEquals(expected, account.getRecoveryPassword());
            account.setNumber(null);
            assertEquals(expected, account.getRecoveryPassword());
            account.setRegistrationLockPin(null);
            final var deviceId = SignalAccount.class.getDeclaredField("deviceId");
            deviceId.setAccessible(true);
            deviceId.setInt(account, 2);
            assertNull(account.getRecoveryPassword());
            account.setRegistrationLockPin("synthetic-pin");
            assertEquals(expected, account.getRecoveryPassword());
        }
    }

    @Test
    void localSaveBeforeJournalAdvanceCanBeResumedAfterReload() throws Exception {
        final var operationId = UUID.randomUUID();
        String candidate;
        try (final var account = createAccount()) {
            final var rotation = new RecoveryKeyRotationStore(account.getAccountDatabase()).begin(operationId,
                    account.getAccountEntropyPool(), account.getRecoveryKeyRotationSnapshot());
            candidate = rotation.nextEntropyPool();
            account.setAccountEntropyPoolForRotation(new AccountEntropyPool(candidate));
            assertEquals(Stage.PREPARED, journal(account).stage());
        }
        try (final var account = reload()) {
            final var backend = new Backend(account);
            assertEquals(candidate, new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of("check", "server", "storage"), backend.calls);
            assertEquals(List.of(candidate), backend.submittedKeys);
        }
    }

    @Test
    void legacyStorageKeysAreRejectedBeforeAnyKeyOrServerChange() throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            final var storageKey = SignalAccount.class.getDeclaredField("storageKey");
            storageKey.setAccessible(true);
            storageKey.set(account,
                    AccountEntropyPool.Companion.generate().deriveMasterKey().deriveStorageServiceKey());
            assertThrows(UnsupportedRecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(List.of(), backend.calls);
            assertNull(journal(account));
        }
    }

    @Test
    void numericJournalStageCannotTurnAFailedServerUpdateIntoSuccess() throws Exception {
        final var operationId = UUID.randomUUID();
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            final var previousRecoveryPassword = backend.acceptedRecoveryPassword;
            backend.failure = "server";
            assertThrows(IOException.class, () -> new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(Stage.ACTIVE, journal(account).stage());
            assertEquals(previousRecoveryPassword, backend.acceptedRecoveryPassword);
            try (final var connection = account.getAccountDatabase().getConnection();
                 final var statement = connection.prepareStatement(
                         "UPDATE key_value SET value = replace(value, ?, ?) WHERE key = ?")) {
                statement.setString(1, "\"stage\":\"ACTIVE\"");
                statement.setString(2, "\"stage\":2");
                statement.setString(3, "recovery-key-rotation");
                assertEquals(1, statement.executeUpdate());
            }
            backend.calls.clear();
            backend.failure = null;
            assertThrows(IOException.class, () -> new RecoveryKeyHelper(account, backend).rotate(operationId));
            assertEquals(List.of(), backend.calls);
            assertEquals(previousRecoveryPassword, backend.acceptedRecoveryPassword);
        }
    }

    @ParameterizedTest
    @CsvSource({"check,CHECK_ACCOUNT", "prepare,READ_STORAGE", "server,UPDATE_SERVER", "storage,MIGRATE_STORAGE"})
    void failuresExposeTheirPhaseWithoutRecoveryMaterial(final String step, final Phase phase) throws Exception {
        try (final var account = createAccount()) {
            final var backend = new Backend(account);
            backend.failure = step;
            final var previousKey = account.getAccountEntropyPool().getValue();
            final var error = assertThrows(RecoveryKeyRotationException.class,
                    () -> new RecoveryKeyHelper(account, backend).rotate(UUID.randomUUID()));
            assertEquals(phase, error.getPhase());
            assertEquals("IOException", error.getReason());
            assertFalse(error.toString().contains(previousKey));
            assertFalse(error.toString().contains(account.getAccountEntropyPool().getValue()));
            assertNull(error.getCause());
        }
    }

    private SignalAccount createAccount() throws Exception {
        final var account = SignalAccount.create(directory.toFile(),
                "account", null, ACI.parseOrThrow("11111111-1111-4111-8111-111111111111"),
                ServiceEnvironment.STAGING, KeyUtils.generateIdentityKeyPair(),
                KeyUtils.generateIdentityKeyPair(), KeyUtils.createProfileKey(), Settings.DEFAULT);
        account.setAccountEntropyPool(AccountEntropyPool.Companion.generate());
        account.setRegistered(true);
        return account;
    }

    private SignalAccount reload() throws Exception {
        return SignalAccount.load(directory.toFile(), "account", true, Settings.DEFAULT);
    }

    private static RecoveryKeyRotationStore.Rotation journal(final SignalAccount account) throws IOException {
        return new RecoveryKeyRotationStore(account.getAccountDatabase()).get();
    }

    private static final class Backend implements RecoveryKeyHelper.Operations {

        private final SignalAccount account;
        final List<String> calls = new ArrayList<>();
        final List<String> submittedKeys = new ArrayList<>();
        String failure;
        boolean unsupported;
        String acceptedRecoveryPassword;

        Backend(final SignalAccount account) {
            this.account = account;
            this.acceptedRecoveryPassword = account.getRecoveryPassword();
        }

        @Override
        public void checkSupportedAccount() throws IOException, UnsupportedRecoveryKeyRotationException {
            step("check");
            if (unsupported) {
                throw new UnsupportedRecoveryKeyRotationException("Synthetic unsupported server configuration");
            }
        }

        @Override
        public void prepareStorage() throws IOException {
            step("prepare");
        }

        @Override
        public void updateRecoveryPassword(final AccountEntropyPool next) throws IOException {
            assertEquals(Stage.ACTIVE, journal(account).stage());
            assertEquals(next.getValue(), account.getAccountEntropyPool().getValue());
            assertEquals(next.deriveMasterKey().deriveRegistrationRecoveryPassword(), account.getRecoveryPassword());
            submittedKeys.add(next.getValue());
            step("server");
            acceptedRecoveryPassword = next.deriveMasterKey().deriveRegistrationRecoveryPassword();
        }

        @Override
        public void migrateStorage(final AccountEntropyPool previous) throws IOException {
            assertEquals(journal(account).previousEntropyPool(), previous.getValue());
            step("storage");
        }

        private void step(final String name) throws IOException {
            calls.add(name);
            if (name.equals(failure)) {
                throw new IOException(account.getAccountEntropyPool().getValue());
            }
        }
    }
}
