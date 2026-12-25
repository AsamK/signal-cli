package org.asamk.signal.manager.api;

public record CallInfo(
        long callId,
        State state,
        RecipientAddress recipient,
        String inputDeviceName,
        String outputDeviceName,
        boolean isOutgoing,
        GroupId groupId
) {

    public CallInfo(
            long callId,
            State state,
            RecipientAddress recipient,
            String inputDeviceName,
            String outputDeviceName,
            boolean isOutgoing
    ) {
        this(callId, state, recipient, inputDeviceName, outputDeviceName, isOutgoing, null);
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
