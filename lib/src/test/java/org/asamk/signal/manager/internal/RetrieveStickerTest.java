package org.asamk.signal.manager.internal;

import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.manager.storage.stickerPacks.StickerPackStore;
import org.asamk.signal.manager.storage.stickers.StickerPack;
import org.junit.jupiter.api.Test;
import org.signal.libsignal.protocol.InvalidMessageException;
import org.whispersystems.signalservice.api.util.StreamDetails;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RetrieveStickerTest {

    private static final StickerPackId PACK_ID = StickerPackId.deserialize(new byte[]{1, 2});
    private static final byte[] PACK_KEY = {3, 4};
    private static final byte[] DATA = {5, 6, 7};

    private final List<String> calls = new ArrayList<>();
    private final Map<Integer, byte[]> files = new HashMap<>();
    private StickerPack pack = new StickerPack(PACK_ID, PACK_KEY);
    private ManagerImpl.StickerPackDownloader downloader = (id, key) -> files.put(7, DATA);
    private IOException readFailure;

    private final StickerPackStore store = new StickerPackStore(null) {
        @Override
        public StreamDetails retrieveSticker(final StickerPackId packId, final int stickerId) throws IOException {
            assertEquals(PACK_ID, packId);
            calls.add("read " + stickerId);
            if (readFailure != null) {
                throw readFailure;
            }
            final var bytes = files.get(stickerId);
            return bytes == null ? null : new StreamDetails(new ByteArrayInputStream(bytes), "image/webp", bytes.length);
        }
    };

    @Test
    void firstRequestReturnsNewlyDownloadedSticker() throws IOException {
        // After receive --ignore-stickers the pack is known, but there are no local files yet.
        assertArrayEquals(DATA, retrieve(7));
        assertEquals(List.of("read 7", "lookup", "download", "read 7"), calls);

        assertArrayEquals(DATA, retrieve(7));
        assertEquals(List.of("read 7", "lookup", "download", "read 7", "read 7"), calls);
    }

    @Test
    void cachedStickerNeedsNoPackLookup() throws IOException {
        final byte[] cached = {8, 9};
        files.put(2, cached);
        assertArrayEquals(cached, retrieve(2));
        assertEquals(List.of("read 2"), calls);
    }

    @Test
    void missingStickerInDownloadedPackIsStillNotFound() {
        assertThrows(FileNotFoundException.class, () -> retrieve(8));
        assertEquals(List.of("read 8", "lookup", "download", "read 8"), calls);
    }

    @Test
    void unknownPackIsNotDownloaded() {
        pack = null;
        assertThrows(FileNotFoundException.class, () -> retrieve(7));
        assertEquals(List.of("read 7", "lookup"), calls);
    }

    @Test
    void invalidPackDoesNotReturnPartialData() {
        downloader = (id, key) -> {
            files.put(7, DATA);
            throw new InvalidMessageException("invalid pack");
        };
        assertThrows(FileNotFoundException.class, () -> retrieve(7));
        assertEquals(List.of("read 7", "lookup", "download"), calls);
    }

    @Test
    void downloadFailurePropagatesWithoutAnotherRead() {
        final var failure = new IOException("download failed");
        downloader = (id, key) -> {
            throw failure;
        };
        assertSame(failure, assertThrows(IOException.class, () -> retrieve(7)));
        assertEquals(List.of("read 7", "lookup", "download"), calls);
    }

    @Test
    void initialReadFailureIsNotACacheMiss() {
        readFailure = new IOException("read failed");
        assertSame(readFailure, assertThrows(IOException.class, () -> retrieve(7)));
        assertEquals(List.of("read 7"), calls);
    }

    @Test
    void failureOpeningDownloadedStickerPropagates() {
        final var failure = new IOException("read failed");
        downloader = (id, key) -> readFailure = failure;
        assertSame(failure, assertThrows(IOException.class, () -> retrieve(7)));
        assertEquals(List.of("read 7", "lookup", "download", "read 7"), calls);
    }

    private byte[] retrieve(final int stickerId) throws IOException {
        try (final var stream = ManagerImpl.retrieveSticker(PACK_ID, stickerId, store, id -> {
            assertEquals(PACK_ID, id);
            calls.add("lookup");
            return pack;
        }, (id, key) -> {
            assertEquals(PACK_ID, id);
            assertArrayEquals(PACK_KEY, key);
            calls.add("download");
            downloader.download(id, key);
        })) {
            return stream.readAllBytes();
        }
    }
}
