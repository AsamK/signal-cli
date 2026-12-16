package org.asamk.signal.manager.helper;

import org.signal.core.models.storageservice.StorageKey;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.network.service.StorageServiceService;
import org.whispersystems.signalservice.api.storage.RecordIkm;
import org.whispersystems.signalservice.api.storage.SignalStorageManifest;
import org.whispersystems.signalservice.api.storage.SignalStorageRecord;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** Re-encrypts the original records instead of rebuilding their potentially unknown fields. */
final class RecoveryKeyStorage {

    interface Operations {

        Optional<SignalStorageManifest> readManifest(StorageKey key) throws IOException, InvalidKeyException;

        List<SignalStorageRecord> readRecords(StorageKey key, SignalStorageManifest manifest) throws IOException;

        void write(StorageKey key, SignalStorageManifest manifest, List<SignalStorageRecord> records)
                throws IOException;
    }

    private final Operations operations;

    RecoveryKeyStorage(final StorageServiceService service) {
        this(new Operations() {
            @Override
            public Optional<SignalStorageManifest> readManifest(final StorageKey key)
                    throws IOException, InvalidKeyException {
                return switch (service.getStorageManifest(key)) {
                    case StorageServiceService.ManifestResult.Success success -> Optional.of(success.getManifest());
                    case StorageServiceService.ManifestResult.NotFoundError ignored -> Optional.empty();
                    case StorageServiceService.ManifestResult.DecryptionError ignored ->
                            throw new InvalidKeyException("Cannot decrypt the storage manifest");
                    case StorageServiceService.ManifestResult.NetworkError error -> throw error.getException();
                    case StorageServiceService.ManifestResult.StatusCodeError error -> throw error.getException();
                };
            }

            @Override
            public List<SignalStorageRecord> readRecords(final StorageKey key, final SignalStorageManifest manifest)
                    throws IOException {
                return switch (service.readStorageRecords(key, manifest.recordIkm, manifest.storageIds)) {
                    case StorageServiceService.StorageRecordResult.Success success -> success.getRecords();
                    case StorageServiceService.StorageRecordResult.DecryptionError ignored ->
                            throw new IOException("Cannot decrypt all account storage records");
                    case StorageServiceService.StorageRecordResult.NetworkError error -> throw error.getException();
                    case StorageServiceService.StorageRecordResult.StatusCodeError error -> throw error.getException();
                };
            }

            @Override
            public void write(final StorageKey key, final SignalStorageManifest manifest,
                    final List<SignalStorageRecord> records) throws IOException {
                switch (service.resetAndWriteStorageRecords(key, manifest, records)) {
                    case StorageServiceService.WriteStorageRecordsResult.Success ignored -> { }
                    case StorageServiceService.WriteStorageRecordsResult.ConflictError ignored ->
                            throw new IOException("Storage changed concurrently; resume the same rotation");
                    case StorageServiceService.WriteStorageRecordsResult.NetworkError error ->
                            throw error.getException();
                    case StorageServiceService.WriteStorageRecordsResult.StatusCodeError error ->
                            throw error.getException();
                }
            }
        });
    }

    RecoveryKeyStorage(final Operations operations) {
        this.operations = operations;
    }

    void verify(final StorageKey key) throws IOException {
        try {
            final var manifest = operations.readManifest(key);
            if (manifest.isPresent()) {
                readAll(key, manifest.get());
            }
        } catch (InvalidKeyException e) {
            throw new IOException("Cannot decrypt account storage; recovery key rotation was not started");
        }
    }

    void rotate(final StorageKey previous, final StorageKey next) throws IOException {
        final Optional<SignalStorageManifest> oldManifest;
        try {
            // A previous write may have succeeded before its response or journal commit was lost.
            final var migrated = operations.readManifest(next);
            if (migrated.isPresent()) {
                readAll(next, migrated.get());
            }
            return;
        } catch (InvalidKeyException ignored) {
            try {
                oldManifest = operations.readManifest(previous);
            } catch (InvalidKeyException e) {
                throw new IOException("Neither rotation key can decrypt account storage; refusing to overwrite it");
            }
        }
        if (oldManifest.isEmpty()) {
            return;
        }
        final var manifest = oldManifest.get();
        final var records = readAll(previous, manifest);
        if (manifest.version < 0 || manifest.version == Long.MAX_VALUE) {
            throw new IOException("Invalid account storage version");
        }
        // Record IKM must also change: the old manifest discloses the old record encryption keys.
        final var updated = new SignalStorageManifest(manifest.version + 1,
                manifest.getSourceDeviceId(), RecordIkm.Companion.generate(), manifest.storageIds);
        operations.write(next, updated, records);
    }

    private List<SignalStorageRecord> readAll(final StorageKey key, final SignalStorageManifest manifest)
            throws IOException {
        if (manifest.storageIds.stream().anyMatch(id -> id.isUnknown())) {
            // The upstream reader returns placeholders, not the contents of unknown record types.
            throw new IOException("Recovery key rotation does not support unknown storage record types");
        }
        final var expected = new HashSet<>(manifest.storageIds);
        final var records = operations.readRecords(key, manifest);
        final var found = new HashSet<>(records.stream().map(SignalStorageRecord::getId).toList());
        if (expected.size() != manifest.storageIds.size() || found.size() != records.size()
                || !expected.equals(found)) {
            throw new IOException("Incomplete or inconsistent account storage; refusing to overwrite it");
        }
        return records;
    }
}
