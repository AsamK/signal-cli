package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.api.NotPrimaryDeviceException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException.Phase;
import org.asamk.signal.manager.api.UnsupportedRecoveryKeyRotationException;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore.Stage;
import org.asamk.signal.manager.storage.SignalAccount;
import org.signal.core.models.AccountEntropyPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.api.messages.multidevice.DeviceInfo;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.asamk.signal.manager.util.Utils.handleResponseExceptionSuspend;

public final class RecoveryKeyHelper {

    private static final Logger logger = LoggerFactory.getLogger(RecoveryKeyHelper.class);

    interface Operations {

        void checkSupportedAccount() throws IOException, UnsupportedRecoveryKeyRotationException;

        void prepareStorage() throws IOException;

        void updateRecoveryPassword(AccountEntropyPool next) throws IOException;

        void migrateStorage(AccountEntropyPool previous) throws IOException;
    }

    private final SignalAccount account;
    private final RecoveryKeyRotationStore rotations;
    private final Operations operations;

    public RecoveryKeyHelper(final Context context) {
        this(context.getAccount(), new Operations() {
            @Override
            public void checkSupportedAccount() throws IOException, UnsupportedRecoveryKeyRotationException {
                final var dependencies = context.getDependencies();
                final List<DeviceInfo> devices = attempt(Phase.CHECK_DEVICES,
                        () -> handleResponseExceptionSuspend(cont -> dependencies.getLinkDeviceApi().getDevices(cont)));
                requireSinglePrimaryDevice(devices, context.getAccount().getDeviceId());
                final List<?> mfaKeys = attempt(Phase.CHECK_MFA,
                        () -> handleResponseExceptionSuspend(cont -> dependencies.getAccountApiV2()
                                .listMfaKeys(context.getAccount().getAccountEntropyPool().deriveMasterKey(), cont)));
                if (mfaKeys == null || !mfaKeys.isEmpty()) {
                    throw new UnsupportedRecoveryKeyRotationException(
                            "Recovery key rotation with second-factor keys is not supported");
                }
            }

            @Override
            public void prepareStorage() throws IOException {
                new RecoveryKeyStorage(context.getDependencies().getStorageServiceRepository()).verify(
                        context.getAccount().getOrCreateStorageKey());
            }

            @Override
            public void updateRecoveryPassword(final AccountEntropyPool next) throws IOException {
                handleResponseExceptionSuspend(cont -> context.getDependencies().getAccountApiV2()
                        .setRegistrationRecoveryPassword(next.deriveMasterKey(), cont));
            }

            @Override
            public void migrateStorage(final AccountEntropyPool previous) throws IOException {
                new RecoveryKeyStorage(context.getDependencies().getStorageServiceRepository()).rotate(
                        previous.deriveMasterKey().deriveStorageServiceKey(),
                        context.getAccount().getOrCreateStorageKey());
            }
        });
    }

    RecoveryKeyHelper(final SignalAccount account, final Operations operations) {
        this.account = account;
        this.rotations = new RecoveryKeyRotationStore(account.getAccountDatabase());
        this.operations = operations;
    }

    public String rotate(final UUID operationId)
            throws IOException, NotPrimaryDeviceException, UnsupportedRecoveryKeyRotationException {
        synchronized (account) {
            if (!account.isPrimaryDevice()) {
                throw new NotPrimaryDeviceException();
            }
            if (!account.isRegistered() || account.getNumber() != null || account.getAccountEntropyPool() == null) {
                throw new UnsupportedRecoveryKeyRotationException(
                        "Recovery key rotation requires a registered numberless primary account");
            }
            if (account.getRegistrationLockPin() != null || account.isMultiDevice()) {
                throw new UnsupportedRecoveryKeyRotationException(
                        "Recovery key rotation with a PIN or linked devices is not supported");
            }
            if (account.needsStorageKeyMigration()) {
                throw new UnsupportedRecoveryKeyRotationException(
                        "Migrate legacy storage keys before rotating the recovery key");
            }
            if (operationId == null) {
                throw new IOException("A stable operation identifier is required for recovery-key rotation");
            }
            var rotation = attempt(Phase.READ_JOURNAL, rotations::get);
            if (rotation != null && rotation.operationId().equals(operationId) && rotation.stage() == Stage.COMPLETE) {
                final var completedKey = rotation.nextEntropyPool();
                perform(Phase.VALIDATE_LOCAL_KEY, () -> requireActiveKey(completedKey));
                return rotation.nextEntropyPool();
            }
            try {
                operations.checkSupportedAccount();
            } catch (IOException | RuntimeException e) {
                throw failure(Phase.CHECK_ACCOUNT, e);
            }
            final var snapshot = attempt(Phase.READ_SNAPSHOT, account::getRecoveryKeyRotationSnapshot);
            rotation = attempt(Phase.PREPARE_JOURNAL,
                    () -> rotations.begin(operationId, account.getAccountEntropyPool(), snapshot));
            final var next = new AccountEntropyPool(rotation.nextEntropyPool());
            if (rotation.stage() == Stage.PREPARED) {
                if (account.getAccountEntropyPool().getValue().equals(rotation.previousEntropyPool())) {
                    perform(Phase.READ_STORAGE, operations::prepareStorage);
                    perform(Phase.SAVE_LOCAL_KEY, () -> account.setAccountEntropyPoolForRotation(next));
                } else {
                    // The local save may have completed before the journal transition failed.
                    perform(Phase.VALIDATE_LOCAL_KEY, () -> requireActiveKey(next.getValue()));
                }
                rotation = attempt(Phase.COMMIT_JOURNAL, () -> rotations.advance(operationId, Stage.ACTIVE));
            }
            perform(Phase.VALIDATE_LOCAL_KEY, () -> requireActiveKey(next.getValue()));
            if (rotation.stage() == Stage.ACTIVE) {
                perform(Phase.UPDATE_SERVER, () -> operations.updateRecoveryPassword(next));
                rotation = attempt(Phase.COMMIT_JOURNAL, () -> rotations.advance(operationId, Stage.SERVER_UPDATED));
            }
            if (rotation.stage() == Stage.SERVER_UPDATED) {
                final var previous = new AccountEntropyPool(rotation.previousEntropyPool());
                perform(Phase.MIGRATE_STORAGE, () -> operations.migrateStorage(previous));
                attempt(Phase.COMMIT_JOURNAL, () -> rotations.advance(operationId, Stage.COMPLETE));
            }
            return next.getValue();
        }
    }

    @FunctionalInterface
    private interface IoSupplier<T> {
        T get() throws IOException;
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static <T> T attempt(final Phase phase, final IoSupplier<T> action) throws IOException {
        logger.debug("Recovery-key rotation phase: {}", phase);
        try {
            final var result = action.get();
            logger.debug("Recovery-key rotation phase completed: {}", phase);
            return result;
        } catch (IOException | RuntimeException e) {
            throw failure(phase, e);
        }
    }

    private static void perform(final Phase phase, final IoAction action) throws IOException {
        attempt(phase, () -> {
            action.run();
            return null;
        });
    }

    private static RecoveryKeyRotationException failure(final Phase phase, final Exception cause) {
        final var error = cause instanceof RecoveryKeyRotationException rotationError
                ? rotationError : new RecoveryKeyRotationException(phase, cause);
        logger.debug("Recovery-key rotation failed during {}: {}", error.getPhase(), error.getReason());
        return error;
    }

    private void requireActiveKey(final String expected) throws IOException {
        if (!expected.equals(account.getAccountEntropyPool().getValue())) {
            throw new IOException("Account recovery key differs from the rotation journal; refusing to continue");
        }
    }

    static void requireSinglePrimaryDevice(final List<DeviceInfo> devices, final int primaryId)
            throws UnsupportedRecoveryKeyRotationException {
        if (devices == null || devices.size() != 1 || devices.getFirst() == null
                || devices.getFirst().getId() != primaryId) {
            throw new UnsupportedRecoveryKeyRotationException(
                    "Recovery key rotation requires exactly one device: the current primary");
        }
    }
}
