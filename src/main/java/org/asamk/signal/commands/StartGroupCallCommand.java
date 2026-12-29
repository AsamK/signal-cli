package org.asamk.signal.commands;

import net.sourceforge.argparse4j.impl.Arguments;
import net.sourceforge.argparse4j.inf.Namespace;
import net.sourceforge.argparse4j.inf.Subparser;

import org.asamk.signal.commands.exceptions.CommandException;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.GroupNotFoundException;
import org.asamk.signal.manager.api.NotAGroupMemberException;
import org.asamk.signal.output.JsonWriter;
import org.asamk.signal.output.OutputWriter;
import org.asamk.signal.output.PlainTextWriter;
import org.asamk.signal.util.CommandUtil;

import java.io.IOException;

public class StartGroupCallCommand implements JsonRpcLocalCommand {

    @Override
    public String getName() {
        return "startGroupCall";
    }

    @Override
    public void attachToSubparser(final Subparser subparser) {
        subparser.help("Start or join an outgoing Signal group call.");
        subparser.addArgument("-g", "--group-id", "--group").required(true).help("Specify the group ID.");
        subparser.addArgument("--ring")
                .action(Arguments.storeTrue())
                .help("Ring all group members once joined to the call.");
    }

    @Override
    public void handleCommand(
            final Namespace ns,
            final Manager m,
            final OutputWriter outputWriter
    ) throws CommandException {
        final var groupId = CommandUtil.getGroupId(ns.getString("group-id"));
        final var ring = Boolean.TRUE.equals(ns.getBoolean("ring"));

        try {
            var callInfo = m.startGroupCall(groupId, ring);
            switch (outputWriter) {
                case PlainTextWriter writer -> {
                    writer.println("Group call started:");
                    writer.println("  Call ID: {}", callInfo.callId());
                    writer.println("  Group ID: {}", callInfo.groupId().toBase64());
                    writer.println("  State: {}", callInfo.state());
                    writer.println("  Input device: {}", callInfo.inputDeviceName());
                    writer.println("  Output device: {}", callInfo.outputDeviceName());
                }
                case JsonWriter writer -> writer.write(new JsonGroupCallInfo(callInfo.callId(),
                        callInfo.groupId().toBase64(),
                        callInfo.state().name(),
                        callInfo.inputDeviceName(),
                        callInfo.outputDeviceName(),
                        "opus",
                        48000,
                        1,
                        20));
            }
        } catch (GroupNotFoundException | NotAGroupMemberException e) {
            throw new UserErrorException("Failed to start group call: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IOErrorException("Failed to start group call: " + e.getMessage(), e);
        }
    }

    private record JsonGroupCallInfo(
            long callId,
            String groupId,
            String state,
            String inputDeviceName,
            String outputDeviceName,
            String codec,
            int sampleRate,
            int channels,
            int ptimeMs
    ) {}
}
