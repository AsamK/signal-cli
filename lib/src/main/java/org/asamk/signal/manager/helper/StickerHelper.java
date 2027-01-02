package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.api.AttachmentInvalidException;
import org.asamk.signal.manager.api.InvalidStickerException;
import org.asamk.signal.manager.api.Message;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.manager.api.StickerPackInvalidException;
import org.asamk.signal.manager.api.StickerPackUrl;
import org.asamk.signal.manager.internal.SignalDependencies;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.stickerPacks.JsonStickerPack;
import org.asamk.signal.manager.storage.stickers.StickerPack;
import org.asamk.signal.manager.util.IOUtils;
import org.asamk.signal.manager.util.KeyUtils;
import org.asamk.signal.manager.util.StickerUtils;
import org.signal.core.util.Hex;
import org.signal.libsignal.protocol.InvalidMessageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.api.messages.SignalServiceDataMessage;
import org.whispersystems.signalservice.api.util.StreamDetails;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

public class StickerHelper {

    private static final Logger logger = LoggerFactory.getLogger(StickerHelper.class);

    private final Context context;
    private final SignalAccount account;
    private final SignalDependencies dependencies;

    public StickerHelper(final Context context) {
        this.account = context.getAccount();
        this.dependencies = context.getDependencies();
        this.context = context;
    }

    public List<org.asamk.signal.manager.api.StickerPack> getStickerPacks() {
        final var stickerPackStore = context.getStickerPackStore();
        return account.getStickerStore().getStickerPacks().stream().map(pack -> {
            if (stickerPackStore.existsStickerPack(pack.packId())) {
                try {
                    final var manifest = stickerPackStore.retrieveManifest(pack.packId());
                    return new org.asamk.signal.manager.api.StickerPack(pack.packId(),
                            new StickerPackUrl(pack.packId(), pack.packKey()),
                            pack.isInstalled(),
                            manifest.title(),
                            manifest.author(),
                            Optional.ofNullable(manifest.cover() == null ? null : manifest.cover().toApi()),
                            manifest.stickers().stream().map(JsonStickerPack.JsonSticker::toApi).toList());
                } catch (Exception e) {
                    logger.warn("Failed to read local sticker pack manifest: {}", e.getMessage(), e);
                }
            }

            return new org.asamk.signal.manager.api.StickerPack(pack.packId(), pack.packKey(), pack.isInstalled());
        }).toList();
    }

    public StickerPackUrl uploadStickerPack(final File path) throws IOException, StickerPackInvalidException {
        final var manifest = StickerUtils.getSignalServiceStickerManifestUpload(path);

        final var packKey = KeyUtils.createStickerUploadKey();
        final var packIdString = dependencies.getMessageSender().uploadStickerManifest(manifest, packKey);
        final var packId = StickerPackId.deserialize(Hex.fromStringCondensed(packIdString));

        final var sticker = new StickerPack(packId, packKey);
        account.getStickerStore().addStickerPack(sticker);
        context.getSyncHelper().sendStickerOperationsMessage(List.of(sticker), List.of());

        return new StickerPackUrl(packId, packKey);
    }

    public void installStickerPack(final StickerPackUrl url) throws IOException {
        final var packId = url.packId();
        final var packKey = url.packKey();
        try {
            retrieveStickerPack(packId, packKey);
        } catch (InvalidMessageException e) {
            throw new IOException(e);
        }

        final var sticker = addOrUpdateStickerPack(packId, packKey, true);
        context.getSyncHelper().sendStickerOperationsMessage(List.of(sticker), List.of());
    }

    public void uninstallStickerPack(final StickerPackId packId) throws InvalidStickerException {
        final var sticker = account.getStickerStore().getStickerPack(packId);
        if (sticker == null) {
            throw new InvalidStickerException("Sticker pack not found");
        }

        // Other devices may have the pack installed even if it's not marked as installed here, e.g. after uploading it.
        account.getStickerStore().updateStickerPackInstalled(packId, false);
        context.getSyncHelper().sendStickerOperationsMessage(List.of(), List.of(sticker));
    }

    /**
     * Creates the sticker for an outgoing message, downloading its pack first if necessary.
     */
    public SignalServiceDataMessage.Sticker createSticker(
            final Message.Sticker sticker
    ) throws IOException, InvalidStickerException, AttachmentInvalidException {
        final var packId = StickerPackId.deserialize(sticker.packId());
        final var stickerId = sticker.stickerId();

        final var stickerPack = account.getStickerStore().getStickerPack(packId);
        if (stickerPack == null) {
            throw new InvalidStickerException("Sticker pack not found");
        }
        final var manifest = getOrRetrieveStickerPack(packId, stickerPack.packKey());
        final var manifestSticker = manifest.stickers()
                .stream()
                .map(JsonStickerPack.JsonSticker::toApi)
                .filter(s -> s.id() == stickerId)
                .findFirst()
                .orElseThrow(() -> new InvalidStickerException("Sticker id not part of this pack"));
        final var streamDetails = context.getStickerPackStore().retrieveSticker(packId, stickerId);
        if (streamDetails == null) {
            throw new InvalidStickerException("Missing local sticker file");
        }
        final var stickerAttachment = context.getAttachmentHelper().createStickerAttachmentStream(streamDetails);
        return new SignalServiceDataMessage.Sticker(packId.serialize(),
                stickerPack.packKey(),
                stickerId,
                manifestSticker.emoji(),
                stickerAttachment);
    }

    public StickerPack addOrUpdateStickerPack(
            final StickerPackId stickerPackId,
            final byte[] stickerPackKey,
            final boolean installed
    ) {
        final var sticker = account.getStickerStore().getStickerPack(stickerPackId);
        if (sticker != null) {
            if (sticker.isInstalled() != installed) {
                account.getStickerStore().updateStickerPackInstalled(sticker.packId(), installed);
            }
            return sticker;
        }

        if (stickerPackKey == null) {
            return null;
        }

        final var newSticker = new StickerPack(-1, stickerPackId, stickerPackKey, installed);
        account.getStickerStore().addStickerPack(newSticker);
        return newSticker;
    }

    private JsonStickerPack getOrRetrieveStickerPack(
            StickerPackId packId,
            byte[] packKey
    ) throws InvalidStickerException {
        try {
            retrieveStickerPack(packId, packKey);
        } catch (InvalidMessageException | IOException e) {
            throw new InvalidStickerException("Failed to retrieve sticker pack");
        }
        final JsonStickerPack manifest;
        try {
            manifest = context.getStickerPackStore().retrieveManifest(packId);
        } catch (IOException e) {
            throw new InvalidStickerException("Failed to load sticker pack manifest");
        }
        return manifest;
    }

    /**
     * Opens a sticker, downloading its pack first if the pack is known but the sticker is not available locally.
     *
     * @return the sticker or null if it could not be found
     */
    public StreamDetails retrieveSticker(final StickerPackId packId, final int stickerId) throws IOException {
        final var stickerPackStore = context.getStickerPackStore();
        final var streamDetails = stickerPackStore.retrieveSticker(packId, stickerId);
        if (streamDetails != null) {
            return streamDetails;
        }

        final var pack = account.getStickerStore().getStickerPack(packId);
        if (pack == null) {
            return null;
        }

        try {
            retrieveStickerPack(packId, pack.packKey());
        } catch (InvalidMessageException e) {
            logger.warn("Failed to download sticker pack");
            return null;
        }
        return stickerPackStore.retrieveSticker(packId, stickerId);
    }

    public void retrieveStickerPack(StickerPackId packId, byte[] packKey) throws InvalidMessageException, IOException {
        if (context.getStickerPackStore().existsStickerPack(packId)) {
            logger.debug("Sticker pack {} already downloaded.", Hex.toStringCondensed(packId.serialize()));
            return;
        }
        logger.debug("Retrieving sticker pack {}.", Hex.toStringCondensed(packId.serialize()));
        final var messageReceiver = dependencies.getMessageReceiver();
        final var manifest = messageReceiver.retrieveStickerManifest(packId.serialize(), packKey);

        final var stickerIds = new HashSet<Integer>();
        if (manifest.getCover().isPresent()) {
            stickerIds.add(manifest.getCover().get().getId());
        }
        for (var sticker : manifest.getStickers()) {
            stickerIds.add(sticker.getId());
        }

        for (var id : stickerIds) {
            try (final var inputStream = messageReceiver.retrieveSticker(packId.serialize(), packKey, id)) {
                context.getStickerPackStore().storeSticker(packId, id, o -> IOUtils.copyStream(inputStream, o));
            }
        }

        final var jsonManifest = new JsonStickerPack(manifest.getTitle().orElse(null),
                manifest.getAuthor().orElse(null),
                manifest.getCover()
                        .map(c -> new JsonStickerPack.JsonSticker(c.getId(),
                                c.getEmoji(),
                                String.valueOf(c.getId()),
                                c.getContentType()))
                        .orElse(null),
                manifest.getStickers()
                        .stream()
                        .map(c -> new JsonStickerPack.JsonSticker(c.getId(),
                                c.getEmoji(),
                                String.valueOf(c.getId()),
                                c.getContentType()))
                        .toList());
        context.getStickerPackStore().storeManifest(packId, jsonManifest);
    }
}
