package org.asamk.signal.manager.helper;

import com.squareup.wire.FieldEncoding;

import org.junit.jupiter.api.Test;
import org.signal.core.models.AccountEntropyPool;
import org.signal.core.models.storageservice.StorageKey;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.whispersystems.signalservice.api.storage.RecordIkm;
import org.whispersystems.signalservice.api.storage.SignalStorageCipher;
import org.whispersystems.signalservice.api.storage.SignalStorageManifest;
import org.whispersystems.signalservice.api.storage.SignalStorageRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.StorageRecord;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecoveryKeyStorageTest {

    @Test
    void preservesOriginalProtobufIncludingUnknownFieldsAndChangesRecordEncryptionKeys() throws Exception {
        for (final var useRecordIkm : List.of(false, true)) {
            final var backend = new Backend();
            final var builder = new StorageRecord.Builder();
            builder.addUnknownField(9000, FieldEncoding.VARINT, 123L);
            final var record = new SignalStorageRecord(StorageId.forAccount(new byte[16]), builder.build());
            backend.records = List.of(record);
            backend.manifest = new SignalStorageManifest(7, 1,
                    useRecordIkm ? RecordIkm.Companion.generate() : null, List.of(record.getId()));
            final var previousManifest = backend.manifest;
            final var storage = new RecoveryKeyStorage(backend);
            storage.verify(backend.previous);
            assertEquals(0, backend.writes);
            storage.rotate(backend.previous, backend.next);
            assertEquals(1, backend.writes);
            assertEquals(8, backend.manifest.version);
            assertNotNull(backend.manifest.recordIkm);
            assertEquals(previousManifest.storageIds, backend.manifest.storageIds);
            assertArrayEquals(record.getProto().encode(), backend.records.getFirst().getProto().encode());
            final var oldRecordKey = previousManifest.recordIkm == null
                    ? backend.previous.deriveItemKey(record.getId().getRaw())
                    : previousManifest.recordIkm.deriveStorageItemKey(record.getId().getRaw());
            final var newRecordKey = backend.manifest.recordIkm.deriveStorageItemKey(record.getId().getRaw());
            final var ciphertext = SignalStorageCipher.encrypt(newRecordKey, record.getProto().encode());
            assertArrayEquals(record.getProto().encode(), SignalStorageCipher.decrypt(newRecordKey, ciphertext));
            assertThrows(InvalidKeyException.class, () -> SignalStorageCipher.decrypt(oldRecordKey, ciphertext));
        }
    }

    @Test
    void writeAcceptedBeforeTimeoutIsRecognizedOnResumeWithoutAnotherWrite() throws Exception {
        final var backend = new Backend();
        backend.loseResponse = true;
        final var storage = new RecoveryKeyStorage(backend);
        assertThrows(IOException.class, () -> storage.rotate(backend.previous, backend.next));
        backend.loseResponse = false;
        storage.rotate(backend.previous, backend.next);
        assertEquals(1, backend.writes);
    }

    @Test
    void networkErrorDoesNotTriggerFallbackOrOverwrite() {
        final var backend = new Backend();
        backend.failReads = true;
        assertThrows(IOException.class, () -> new RecoveryKeyStorage(backend).rotate(backend.previous, backend.next));
        assertEquals(List.of(backend.next), backend.reads);
        assertEquals(0, backend.writes);
    }

    @Test
    void unreadableOrMissingRecordsPreventAnyWrite() {
        final var backend = new Backend();
        backend.manifest = new SignalStorageManifest(7, 1, null,
                List.of(StorageId.forAccount(new byte[16])));
        final var storage = new RecoveryKeyStorage(backend);
        assertThrows(IOException.class, () -> storage.verify(backend.previous));
        assertThrows(IOException.class, () -> storage.rotate(backend.previous, backend.next));
        backend.failRecordReads = true;
        assertThrows(IOException.class, () -> storage.verify(backend.previous));
        assertEquals(0, backend.writes);
    }

    @Test
    void unknownRecordTypesAreRefusedInsteadOfWritingUpstreamPlaceholders() {
        final var backend = new Backend();
        backend.manifest = new SignalStorageManifest(7, 1, null,
                List.of(StorageId.forType(new byte[16], 9000)));
        assertThrows(IOException.class, () -> new RecoveryKeyStorage(backend).verify(backend.previous));
        assertThrows(IOException.class, () -> new RecoveryKeyStorage(backend).rotate(backend.previous, backend.next));
        assertEquals(0, backend.writes);
    }

    @Test
    void absentStorageNeedsNoWrite() throws Exception {
        final var backend = new Backend();
        backend.manifest = null;
        final var storage = new RecoveryKeyStorage(backend);
        storage.verify(backend.previous);
        storage.rotate(backend.previous, backend.next);
        assertEquals(0, backend.writes);
    }

    @Test
    void conflictingWriteCanBeRetriedWithoutDiscardingTheCurrentManifest() throws Exception {
        final var backend = new Backend();
        backend.failWrites = true;
        final var storage = new RecoveryKeyStorage(backend);
        assertThrows(IOException.class, () -> storage.rotate(backend.previous, backend.next));
        assertEquals(7, backend.manifest.version);
        backend.failWrites = false;
        storage.rotate(backend.previous, backend.next);
        assertEquals(8, backend.manifest.version);
        assertEquals(1, backend.writes);
    }

    @Test
    void duplicateStorageIdentifiersAndOverflowingVersionsAreRefused() {
        final var backend = new Backend();
        final var id = StorageId.forAccount(new byte[16]);
        backend.manifest = new SignalStorageManifest(7, 1, null, List.of(id, id));
        backend.records = List.of(new SignalStorageRecord(id, new StorageRecord.Builder().build()));
        final var storage = new RecoveryKeyStorage(backend);
        assertThrows(IOException.class, () -> storage.verify(backend.previous));
        backend.manifest = new SignalStorageManifest(Long.MAX_VALUE, 1, null, List.of(id));
        assertThrows(IOException.class, () -> storage.rotate(backend.previous, backend.next));
        assertEquals(0, backend.writes);
    }

    private static final class Backend implements RecoveryKeyStorage.Operations {

        final StorageKey previous = AccountEntropyPool.Companion.generate().deriveMasterKey().deriveStorageServiceKey();
        final StorageKey next = AccountEntropyPool.Companion.generate().deriveMasterKey().deriveStorageServiceKey();
        final List<StorageKey> reads = new ArrayList<>();
        StorageKey active = previous;
        SignalStorageManifest manifest = new SignalStorageManifest(7, 1, null, List.of());
        List<SignalStorageRecord> records = List.of();
        int writes;
        boolean loseResponse;
        boolean failReads;
        boolean failRecordReads;
        boolean failWrites;

        @Override
        public Optional<SignalStorageManifest> readManifest(final StorageKey key)
                throws IOException, InvalidKeyException {
            reads.add(key);
            if (failReads) {
                throw new IOException("Synthetic network failure");
            }
            if (manifest == null) {
                return Optional.empty();
            }
            if (key != active) {
                throw new InvalidKeyException("Synthetic wrong key");
            }
            return Optional.of(manifest);
        }

        @Override
        public List<SignalStorageRecord> readRecords(final StorageKey key, final SignalStorageManifest manifest)
                throws IOException {
            if (failRecordReads) {
                throw new IOException("Synthetic unreadable record");
            }
            return records;
        }

        @Override
        public void write(final StorageKey key, final SignalStorageManifest manifest,
                final List<SignalStorageRecord> records) throws IOException {
            if (failWrites) {
                throw new IOException("Synthetic version conflict");
            }
            assertEquals(this.manifest.version + 1, manifest.version);
            this.active = key;
            this.manifest = manifest;
            this.records = records;
            writes++;
            if (loseResponse) {
                throw new IOException("Synthetic lost acknowledgement");
            }
        }
    }
}
