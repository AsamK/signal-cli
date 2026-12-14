package org.asamk.signal.dbus;

import org.asamk.Signal;
import org.asamk.signal.DbusConfig;
import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.MessageEnvelope;
import org.asamk.signal.manager.api.RecipientAddress;
import org.freedesktop.dbus.bin.EmbeddedDBusDaemon;
import org.freedesktop.dbus.config.DBusSysProps;
import org.freedesktop.dbus.connections.BusAddress;
import org.freedesktop.dbus.connections.impl.DBusConnection;
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder;
import org.freedesktop.dbus.exceptions.DBusException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Timeout(20)
class DbusReceiveMessageHandlerTest {

    private static final String SENDER_ACI = "22222222-2222-4222-8222-222222222222";
    private static final GroupId GROUP_ID = GroupId.unknownVersion(new byte[32]);
    private static final String MACHINE_ID = "0123456789abcdef0123456789abcdef";

    @TempDir
    Path tempDir;

    private EmbeddedDBusDaemon daemon;
    private DBusConnection senderConnection;
    private DBusConnection receiverConnection;
    private final BlockingQueue<Signal.MessageReceived> messages = new LinkedBlockingQueue<>();
    private final BlockingQueue<Signal.MessageReceivedV2> messagesV2 = new LinkedBlockingQueue<>();

    @BeforeEach
    void setUp() throws Exception {
        final var address = BusAddress.of("unix:path=" + tempDir.resolve("bus"));
        daemon = new EmbeddedDBusDaemon(address.getListenerAddress());
        daemon.startInBackgroundAndWait(10_000);
        final var machineIdFile = Files.writeString(tempDir.resolve("machine-id"), MACHINE_ID);
        senderConnection = connect(address, machineIdFile);
        receiverConnection = connect(address, machineIdFile);
        receiverConnection.addSigHandler(Signal.MessageReceived.class, messages::add);
        receiverConnection.addSigHandler(Signal.MessageReceivedV2.class, messagesV2::add);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (receiverConnection != null) {
            receiverConnection.close();
        }
        if (senderConnection != null) {
            senderConnection.close();
        }
        if (daemon != null) {
            daemon.close();
        }
    }

    // dbus-java needs a non-empty machine-id file, which build containers often don't have. Only the session bus
    // builder takes the path of one, so the session bus address is set to the embedded daemon while building.
    private static DBusConnection connect(final BusAddress address, final Path machineIdFile) throws DBusException {
        final var previousAddress = System.getProperty(DBusSysProps.DBUS_SESSION_BUS_ADDRESS);
        System.setProperty(DBusSysProps.DBUS_SESSION_BUS_ADDRESS, address.toString());
        try {
            return DBusConnectionBuilder.forSessionBus(machineIdFile.toString()).withShared(false).build();
        } finally {
            if (previousAddress == null) {
                System.clearProperty(DBusSysProps.DBUS_SESSION_BUS_ADDRESS);
            } else {
                System.setProperty(DBusSysProps.DBUS_SESSION_BUS_ADDRESS, previousAddress);
            }
        }
    }

    @Test
    void groupMessageIsEmittedAsMessageReceived() throws Exception {
        final var handler = new DbusReceiveMessageHandler(senderConnection, DbusConfig.getObjectPath());

        handler.handleMessage(groupMessage(false, Optional.of("Hello group")), null);

        assertReceived("Hello group");
    }

    @Test
    void groupUpdateIsEmittedAsMessageReceivedWithEmptyText() throws Exception {
        final var handler = new DbusReceiveMessageHandler(senderConnection, DbusConfig.getObjectPath());

        handler.handleMessage(groupMessage(true, Optional.empty()), null);

        assertReceived("");
    }

    private void assertReceived(final String expectedMessage) throws InterruptedException {
        final var message = messages.poll(5, TimeUnit.SECONDS);
        assertNotNull(message);
        assertEquals(SENDER_ACI, message.getSender());
        assertArrayEquals(GROUP_ID.serialize(), message.getGroupId());
        assertEquals(expectedMessage, message.getMessage());

        final var messageV2 = messagesV2.poll(5, TimeUnit.SECONDS);
        assertNotNull(messageV2);
        assertEquals(SENDER_ACI, messageV2.getSender());
        assertArrayEquals(GROUP_ID.serialize(), messageV2.getGroupId());
        assertEquals(expectedMessage, messageV2.getMessage());
    }

    private static MessageEnvelope groupMessage(final boolean isGroupUpdate, final Optional<String> body) {
        final var data = new MessageEnvelope.Data(1000,
                Optional.of(new MessageEnvelope.Data.GroupContext(GROUP_ID, isGroupUpdate, 2)),
                Optional.empty(),
                Optional.empty(),
                body,
                0,
                false,
                false,
                false,
                false,
                false,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                List.of(),
                List.of(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        return new MessageEnvelope(Optional.of(new RecipientAddress(UUID.fromString(SENDER_ACI))),
                1,
                1000,
                0,
                0,
                false,
                Optional.empty(),
                Optional.empty(),
                Optional.of(data),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }
}
