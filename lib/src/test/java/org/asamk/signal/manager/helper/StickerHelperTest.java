package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.Settings;
import org.asamk.signal.manager.api.InvalidStickerException;
import org.asamk.signal.manager.api.Message;
import org.asamk.signal.manager.api.ServiceEnvironment;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.stickerPacks.JsonStickerPack;
import org.asamk.signal.manager.storage.stickerPacks.StickerPackStore;
import org.asamk.signal.manager.storage.stickers.StickerPack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.InvalidMessageException;
import org.whispersystems.signalservice.api.messages.SendMessageResult;
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentPointer;
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentStream;
import org.whispersystems.signalservice.internal.push.http.ResumableUploadSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    private final List<StickerPackId> removedPacks = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        account = SignalAccount.createLinkedAccount(directory.resolve("data").toFile(),
                "account",
                ServiceEnvironment.STAGING,
                Settings.DEFAULT);
        stickerPackStore = new StickerPackStore(directory.resolve("stickers").toFile());
        context = new Context(account, null, null, null, null, stickerPackStore) {
            @Override
            public AttachmentHelper getAttachmentHelper() {
                return new AttachmentHelper(new FakeUploader(), () -> directory.toFile());
            }

            @Override
            public SyncHelper getSyncHelper() {
                return new SyncHelper(this) {
                    @Override
                    public SendMessageResult sendStickerOperationsMessage(
                            final List<StickerPack> installStickers,
                            final List<StickerPack> removeStickers
                    ) {
                        assertEquals(List.of(), installStickers);
                        removeStickers.forEach(s -> removedPacks.add(s.packId()));
                        return null;
                    }
                };
            }
        };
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

    @Test
    void listsPacksWithAndWithoutLocalManifest() throws IOException {
        addKnownPack();
        final var helper = new FakeDownloadStickerHelper(() -> {});

        final var withoutManifest = helper.getStickerPacks();
        assertEquals(1, withoutManifest.size());
        assertEquals(PACK_ID, withoutManifest.getFirst().packId());
        assertEquals("", withoutManifest.getFirst().title());
        assertEquals(List.of(), withoutManifest.getFirst().stickers());

        storeSticker(DATA);
        storeManifest();
        final var withManifest = helper.getStickerPacks();
        assertEquals(1, withManifest.size());
        assertEquals("title", withManifest.getFirst().title());
        assertEquals("author", withManifest.getFirst().author());
        assertEquals(Optional.empty(), withManifest.getFirst().cover());
        assertEquals(List.of(new org.asamk.signal.manager.api.StickerPack.Sticker(9, "first", "image/webp"),
                        new org.asamk.signal.manager.api.StickerPack.Sticker(STICKER_ID, "second", "image/webp")),
                withManifest.getFirst().stickers());
        assertEquals(0, helper.downloads);
    }

    @Test
    void stickerOfUnknownPackCannotBeSent() {
        final var helper = new FakeDownloadStickerHelper(() -> {});

        assertInvalidSticker("Sticker pack not found", helper, 0);
        assertEquals(0, helper.downloads);
    }

    @Test
    void stickerMissingFromPackCannotBeSent() {
        addKnownPack();
        final var helper = new FakeDownloadStickerHelper(() -> {
            storeSticker(DATA);
            storeManifest();
        });

        // Valid as list index, but not as id
        assertInvalidSticker("Sticker id not part of this pack", helper, 1);
        assertInvalidSticker("Missing local sticker file", helper, 9);
    }

    @Test
    void stickerToSendIsLookedUpById() throws Exception {
        addKnownPack();
        storeSticker(DATA);
        storeManifest();

        assertSentSticker();
    }

    @Test
    void stickerToSendIsLookedUpByFileNameInOldManifestWithoutIds() throws Exception {
        addKnownPack();
        storeSticker(DATA);
        storeManifest(null, null);

        assertSentSticker();
    }

    @Test
    void uninstalledPackIsRemovedFromOtherDevicesAndCanStillBeSent() throws Exception {
        account.getStickerStore().addStickerPack(new StickerPack(-1, PACK_ID, PACK_KEY, true));
        storeSticker(DATA);
        storeManifest();

        new FakeDownloadStickerHelper(() -> {}).uninstallStickerPack(PACK_ID);

        final var pack = account.getStickerStore().getStickerPack(PACK_ID);
        assertFalse(pack.isInstalled());
        assertTrue(pack.deletedTimestamp() > 0);
        assertEquals(List.of(PACK_ID), removedPacks);
        assertSentSticker();
    }

    @Test
    void packInstalledOnlyOnOtherDevicesIsRemovedThere() throws Exception {
        // After an upload the pack is known, but not marked as installed.
        addKnownPack();

        new FakeDownloadStickerHelper(() -> {}).uninstallStickerPack(PACK_ID);

        assertEquals(List.of(PACK_ID), removedPacks);
    }

    @Test
    void unknownPackCannotBeUninstalled() {
        final var helper = new FakeDownloadStickerHelper(() -> {});

        assertThrows(InvalidStickerException.class, () -> helper.uninstallStickerPack(PACK_ID));
        assertEquals(List.of(), removedPacks);
    }

    private void assertSentSticker() throws Exception {
        final var sticker = new FakeDownloadStickerHelper(() -> {}).createSticker(new Message.Sticker(PACK_ID.serialize(),
                STICKER_ID));
        try (final var stream = sticker.getAttachment().asStream().getInputStream()) {
            assertArrayEquals(DATA, stream.readAllBytes());
        }
        assertArrayEquals(PACK_ID.serialize(), sticker.getPackId());
        assertArrayEquals(PACK_KEY, sticker.getPackKey());
        assertEquals(STICKER_ID, sticker.getStickerId());
        assertEquals("second", sticker.getEmoji());
    }

    private static void assertInvalidSticker(final String message, final StickerHelper helper, final int stickerId) {
        final var error = assertThrows(InvalidStickerException.class,
                () -> helper.createSticker(new Message.Sticker(PACK_ID.serialize(), stickerId)));
        assertEquals(message, error.getMessage());
    }

    private void storeManifest() throws IOException {
        storeManifest(9, STICKER_ID);
    }

    private void storeManifest(final Integer firstId, final Integer secondId) throws IOException {
        stickerPackStore.storeManifest(PACK_ID,
                new JsonStickerPack("title",
                        "author",
                        null,
                        List.of(new JsonStickerPack.JsonSticker(firstId, "first", "9", "image/webp"),
                                new JsonStickerPack.JsonSticker(secondId,
                                        "second",
                                        String.valueOf(STICKER_ID),
                                        "image/webp"))));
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

    private static class FakeUploader implements AttachmentHelper.Uploader {

        @Override
        public ResumableUploadSpec getResumableUploadSpec(final long ciphertextLength) {
            return null;
        }

        @Override
        public SignalServiceAttachmentPointer upload(final SignalServiceAttachmentStream stream) {
            throw new AssertionError("Stickers are uploaded when the message is sent");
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
