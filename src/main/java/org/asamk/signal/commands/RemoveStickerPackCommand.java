package org.asamk.signal.commands;

import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.InvalidStickerException;
import org.asamk.signal.manager.api.StickerPackId;
import org.asamk.signal.output.OutputWriter;
import org.asamk.signal.util.Hex;

public class RemoveStickerPackCommand implements JsonRpcLocalCommand {

    @Override
    public String getName() {
        return "removeStickerPack";
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Uninstall a sticker pack for this account.");
        subparser.addArgument("--pack-id").required(true).nargs("+").help("The ID of the sticker pack.");
    }

    @Override
    public void handleCommand(
            final Namespace ns,
            final Manager m,
            final OutputWriter outputWriter
    ) throws CommandException {
        for (final var packId : ns.<String>getList("pack-id")) {
            try {
                m.uninstallStickerPack(StickerPackId.deserialize(Hex.toByteArray(packId)));
            } catch (InvalidStickerException e) {
                throw new UserErrorException("Failed to uninstall sticker pack " + packId + ": " + e.getMessage(), e);
            }
        }
    }
}
