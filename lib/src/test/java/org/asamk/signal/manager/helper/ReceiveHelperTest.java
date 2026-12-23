package org.asamk.signal.manager.helper;

import org.junit.jupiter.api.Test;
import org.signal.core.util.UptimeSleepTimer;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;
import org.whispersystems.signalservice.api.websocket.SignalWebSocket;
import org.whispersystems.signalservice.api.websocket.WebSocketUnavailableException;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReceiveHelperTest {

    @Test
    void readingWithoutConnectionIsDetectedAsClosed() {
        final var socket = new SignalWebSocket.AuthenticatedWebSocket(() -> {
            throw new AssertionError("Reading must not connect");
        }, () -> true, new UptimeSleepTimer(), 30_000);

        final var exception = assertThrows(IOException.class, () -> socket.readMessageBatch(1000, 1, batch -> {
        }));

        assertTrue(ReceiveHelper.isConnectionClosed(exception));
    }

    @Test
    void closedAndReplacedConnectionsAreDetectedAsClosed() {
        assertTrue(ReceiveHelper.isConnectionClosed(new WebSocketUnavailableException()));
        assertTrue(ReceiveHelper.isConnectionClosed(new IOException("Connection closed!")));
        assertTrue(ReceiveHelper.isConnectionClosed(new NonSuccessfulResponseCodeException(4409,
                "Connected elsewhere")));
    }

    @Test
    void otherErrorsAreNotDetectedAsClosed() {
        assertFalse(ReceiveHelper.isConnectionClosed(new IOException("Other")));
        assertFalse(ReceiveHelper.isConnectionClosed(new IOException()));
        assertFalse(ReceiveHelper.isConnectionClosed(new NonSuccessfulResponseCodeException(403)));
    }
}
