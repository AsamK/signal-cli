package org.asamk.signal.commands;

import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.UnregisteredRecipientException;
import org.asamk.signal.output.OutputWriter;
import org.asamk.signal.util.CommandUtil;

import java.io.IOException;

public class RingGroupCallCommand implements JsonRpcLocalCommand {

    @Override
    public String getName() {
        return "ringGroupCall";
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Ring members in an active Signal group call.");
        subparser.addArgument("--call-id").type(long.class).required(true).help("The active group call ID.");
        subparser.addArgument("--recipient")
                .help("Optional phone number or UUID to ring a single group member instead of the whole group.");
    }

    @Override
    public void handleCommand(
            final Namespace ns,
            final Manager m,
            final OutputWriter outputWriter
    ) throws CommandException {
        if (!(ns.get("call-id") instanceof Number callIdNumber)) {
            throw new UserErrorException("No call ID given");
        }
        final long callId = callIdNumber.longValue();
        final var recipientStr = ns.getString("recipient");
        final var recipient = recipientStr == null
                ? null
                : CommandUtil.getSingleRecipientIdentifier(recipientStr, m.getSelfNumber());

        try {
            m.ringGroupCall(callId, recipient);
        } catch (UnregisteredRecipientException e) {
            throw new UserErrorException("Recipient not registered: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IOErrorException("Failed to ring group call: " + e.getMessage(), e);
        }
    }
}
