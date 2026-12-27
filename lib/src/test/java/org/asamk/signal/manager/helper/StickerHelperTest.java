package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.stickerPacks.StickerPackStore;
import org.asamk.signal.manager.storage.stickers.StickerPack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.InvalidMessageException;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StickerHelperTest {

    private static final StickerPackId PACK_ID = StickerPackId.deserialize(new byte[]{1, 2});
    private static final byte[] PACK_KEY = {3, 4};
    private static final int STICKER_ID = 7;
    private static final byte[] DATA = {5, 6, 7};

    @TempDir
    Path directory;

    private SignalAccount account;
    private StickerPackStore stickerPackStore;
    private Context context;

    @BeforeEach
    void setUp() throws IOException {
        account = SignalAccount.createLinkedAccount(directory.resolve("data").toFile(),
                "account",
                ServiceEnvironment.STAGING,
                Settings.DEFAULT);
        stickerPackStore = new StickerPackStore(directory.resolve("stickers").toFile());
        context = new Context(account, null, null, null, null, stickerPackStore);
    }

    @AfterEach
    void tearDown() {
        context.close();
        account.close();
    }

    @Test
    void firstRequestReturnsNewlyDownloadedSticker() throws IOException {
        // After receive --ignore-stickers the pack is known, but there are no local files yet.
        addKnownPack();
        final var helper = new FakeDownloadStickerHelper(() -> storeSticker(DATA));

        assertArrayEquals(DATA, read(helper, STICKER_ID));
        assertEquals(1, helper.downloads);

        assertArrayEquals(DATA, read(helper, STICKER_ID));
        assertEquals(1, helper.downloads);
    }

    @Test
    void cachedStickerIsNotDownloaded() throws IOException {
        addKnownPack();
        storeSticker(DATA);
        final var helper = new FakeDownloadStickerHelper(() -> {});

        assertArrayEquals(DATA, read(helper, STICKER_ID));
        assertEquals(0, helper.downloads);
    }

    @Test
    void stickerMissingFromDownloadedPackIsNotFound() throws IOException {
        addKnownPack();
        final var helper = new FakeDownloadStickerHelper(() -> storeSticker(DATA));

        assertNull(helper.retrieveSticker(PACK_ID, STICKER_ID + 1));
        assertEquals(1, helper.downloads);
    }

    @Test
    void unknownPackIsNotDownloaded() throws IOException {
        final var helper = new FakeDownloadStickerHelper(() -> storeSticker(DATA));

        assertNull(helper.retrieveSticker(PACK_ID, STICKER_ID));
        assertEquals(0, helper.downloads);
    }

    @Test
    void invalidPackDoesNotReturnPartialData() throws IOException {
        addKnownPack();
        final var helper = new FakeDownloadStickerHelper(() -> {
            storeSticker(DATA);
            throw new InvalidMessageException("invalid pack");
        });

        assertNull(helper.retrieveSticker(PACK_ID, STICKER_ID));
        assertEquals(1, helper.downloads);
    }

    @Test
    void downloadFailurePropagates() {
        addKnownPack();
        final var failure = new IOException("download failed");
        final var helper = new FakeDownloadStickerHelper(() -> {
            throw failure;
        });

        assertSame(failure, assertThrows(IOException.class, () -> helper.retrieveSticker(PACK_ID, STICKER_ID)));
    }

    private void addKnownPack() {
        account.getStickerStore().addStickerPack(new StickerPack(PACK_ID, PACK_KEY));
    }

    private void storeSticker(final byte[] data) throws IOException {
        stickerPackStore.storeSticker(PACK_ID, STICKER_ID, o -> o.write(data));
    }

    private static byte[] read(final StickerHelper helper, final int stickerId) throws IOException {
        try (final var stream = helper.retrieveSticker(PACK_ID, stickerId).getStream()) {
            return stream.readAllBytes();
        }
    }

    private interface Download {

        void run() throws InvalidMessageException, IOException;
    }

    /**
     * Replaces only the download from the server.
     */
    private class FakeDownloadStickerHelper extends StickerHelper {

        private final Download download;
        private int downloads = 0;

        FakeDownloadStickerHelper(final Download download) {
            super(context);
            this.download = download;
        }

        @Override
        public void retrieveStickerPack(
                final StickerPackId packId,
                final byte[] packKey
        ) throws InvalidMessageException, IOException {
            assertEquals(PACK_ID, packId);
            assertArrayEquals(PACK_KEY, packKey);
            downloads++;
            download.run();
        }
    }
}
