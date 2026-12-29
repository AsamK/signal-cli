package org.asamk.signal.commands;

import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.output.OutputWriter;

import java.io.IOException;

public class LeaveGroupCallCommand implements JsonRpcLocalCommand {

    @Override
    public String getName() {
        return "leaveGroupCall";
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Leave an active Signal group call.");
        subparser.addArgument("--call-id").type(long.class).required(true).help("The active group call ID to leave.");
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

        try {
            m.leaveGroupCall(callId);
        } catch (IOException e) {
            throw new IOErrorException("Failed to leave group call: " + e.getMessage(), e);
        }
    }
}
