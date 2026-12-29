package org.asamk.signal.manager.api;

import java.util.List;

public record CallInfo(
        long callId,
        State state,
        RecipientAddress recipient,
        String inputDeviceName,
        String outputDeviceName,
        boolean isOutgoing,
        GroupId groupId,
        List<String> participants,
        String speaker,
        String camera
) {

    public CallInfo(
            long callId,
            State state,
            RecipientAddress recipient,
            String inputDeviceName,
            String outputDeviceName,
            boolean isOutgoing
    ) {
        this(callId, state, recipient, inputDeviceName, outputDeviceName, isOutgoing, null, null, null, null);
    }

    public CallInfo(
            long callId,
            State state,
            RecipientAddress recipient,
            String inputDeviceName,
            String outputDeviceName,
            boolean isOutgoing,
            GroupId groupId
    ) {
        this(callId, state, recipient, inputDeviceName, outputDeviceName, isOutgoing, groupId, null, null, null);
    }

    public enum State {
        IDLE,
        RINGING_INCOMING,
        RINGING_OUTGOING,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        ENDED
    }
}
