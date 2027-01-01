package org.asamk.signal.commands;

import net.sourceforge.argparse4j.impl.Arguments;
import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.OutputType;
import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.NotPrimaryDeviceException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException;
import org.asamk.signal.manager.api.UnsupportedRecoveryKeyRotationException;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.output.OutputWriter;
import org.asamk.signal.output.PlainTextWriter;

import java.io.IOException;
import java.util.List;
import java.util.SequencedCollection;
import java.util.UUID;

public class RotateRecoveryKeyCommand implements LocalCommand {

    @Override
    public String getName() {
        return "rotateRecoveryKey";
    }

    @Override
    public SequencedCollection<OutputType> getSupportedOutputTypes() {
        return List.of(OutputType.PLAIN_TEXT, OutputType.JSON);
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Rotate a numberless primary account's recovery key. Output contains the new secret.");
        subparser.addArgument("--operation-id").required(true)
                .help("Unique UUID for this rotation; reuse the SAME UUID when resuming after any error.");
        subparser.addArgument("--confirm-no-backups").action(Arguments.storeTrue())
                .help("Confirm this account does not use Signal Secure Backups; backup rotation is not supported.");
    }

    @Override
    public void handleCommand(
            final Namespace ns,
            final Manager manager,
            final OutputWriter outputWriter
    ) throws CommandException {
        if (!Boolean.TRUE.equals(ns.get("confirm-no-backups"))) {
            throw new UserErrorException("Recovery key rotation requires --confirm-no-backups.");
        }
        final UUID operationId;
        try {
            operationId = UUID.fromString(ns.getString("operation-id"));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new UserErrorException("A valid --operation-id UUID is required.");
        }
        final String key;
        try {
            key = manager.rotateRecoveryKey(operationId);
        } catch (NotPrimaryDeviceException e) {
            throw new UserErrorException("This command doesn't work on linked devices.");
        } catch (UnsupportedRecoveryKeyRotationException e) {
            throw new UserErrorException(e.getMessage());
        } catch (RecoveryKeyRotationException e) {
            throw new IOErrorException(e.getMessage()
                    + ". Resume with the SAME operation id; do not start a new rotation.", null);
        } catch (IOException | RuntimeException e) {
            throw new IOErrorException("Recovery key rotation did not complete. "
                    + "Resume with the SAME operation id; do not start a new rotation.", null);
        }
        switch (outputWriter) {
            case JsonWriter writer -> writer.write(new Response(operationId.toString(), key));
            case PlainTextWriter writer -> writer.println("Recovery key: {}", key);
        }
    }

    private record Response(String operationId, String recoveryKey) {

        @Override
        public String toString() {
            return "RecoveryKeyRotationResponse[operationId=" + operationId + "]";
        }
    }
}
