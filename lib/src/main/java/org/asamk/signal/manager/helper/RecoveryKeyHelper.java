package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.api.NotPrimaryDeviceException;
import org.asamk.signal.manager.api.UnsupportedRecoveryKeyRotationException;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore;
import org.asamk.signal.manager.storage.RecoveryKeyRotationStore.Stage;
import org.asamk.signal.manager.storage.SignalAccount;
import org.signal.core.models.AccountEntropyPool;
import org.whispersystems.signalservice.api.messages.multidevice.DeviceInfo;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.asamk.signal.manager.util.Utils.handleResponseExceptionSuspend;

public final class RecoveryKeyHelper {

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
                final List<DeviceInfo> devices = handleResponseExceptionSuspend(cont -> dependencies.getLinkDeviceApi()
                        .getDevices(cont));
                requireSinglePrimaryDevice(devices, context.getAccount().getDeviceId());
                final List<?> mfaKeys = handleResponseExceptionSuspend(cont -> dependencies.getAccountApiV2()
                        .listMfaKeys(context.getAccount().getAccountEntropyPool().deriveMasterKey(), cont));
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
            var rotation = rotations.get();
            if (rotation != null && rotation.operationId().equals(operationId) && rotation.stage() == Stage.COMPLETE) {
                requireActiveKey(rotation.nextEntropyPool());
                return rotation.nextEntropyPool();
            }
            operations.checkSupportedAccount();
            rotation = rotations.begin(operationId,
                    account.getAccountEntropyPool(),
                    account.getRecoveryKeyRotationSnapshot());
            final var next = new AccountEntropyPool(rotation.nextEntropyPool());
            if (rotation.stage() == Stage.PREPARED) {
                if (account.getAccountEntropyPool().getValue().equals(rotation.previousEntropyPool())) {
                    operations.prepareStorage();
                    account.setAccountEntropyPoolForRotation(next);
                } else {
                    // The local save may have completed before the journal transition failed.
                    requireActiveKey(rotation.nextEntropyPool());
                }
                rotation = rotations.advance(operationId, Stage.ACTIVE);
            }
            requireActiveKey(rotation.nextEntropyPool());
            if (rotation.stage() == Stage.ACTIVE) {
                operations.updateRecoveryPassword(next);
                rotation = rotations.advance(operationId, Stage.SERVER_UPDATED);
            }
            if (rotation.stage() == Stage.SERVER_UPDATED) {
                operations.migrateStorage(new AccountEntropyPool(rotation.previousEntropyPool()));
                rotations.advance(operationId, Stage.COMPLETE);
            }
            return next.getValue();
        }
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
