package org.asamk.signal.commands;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.sourceforge.argparse4j.inf.Namespace;

import org.asamk.signal.OutputType;
import org.asamk.signal.commands.exceptions.IOErrorException;
import org.asamk.signal.commands.exceptions.UserErrorException;
import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.NotPrimaryDeviceException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException;
import org.asamk.signal.manager.api.RecoveryKeyRotationException.Phase;
import org.asamk.signal.manager.api.UnsupportedRecoveryKeyRotationException;
import org.asamk.signal.output.JsonWriter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RotateRecoveryKeyCommandTest {

    private static final String OPERATION = "11111111-2222-4333-8444-555555555555";
    private static final String SECRET = "a".repeat(64);

    @Test
    void outputsTheNewSecretOnlyAsTheRequestedResult() throws Exception {
        final var calls = new AtomicInteger();
        final var output = new AtomicReference<Object>();
        new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                manager(calls, null), (JsonWriter) output::set);
        final var json = new ObjectMapper().valueToTree(output.get());
        assertEquals(OPERATION, json.path("operationId").asText());
        assertEquals(SECRET, json.path("recoveryKey").asText());
        assertFalse(output.get().toString().contains(SECRET));
        assertEquals(1, calls.get());
    }

    @Test
    void backupAcknowledgementAndOperationIdAreRequiredBeforeCallingManager() {
        final var calls = new AtomicInteger();
        final JsonWriter writer = ignored -> { throw new AssertionError("Unexpected output"); };
        final var command = new RotateRecoveryKeyCommand();
        assertThrows(UserErrorException.class,
                () -> command.handleCommand(arguments(false, OPERATION), manager(calls, null), writer));
        assertThrows(UserErrorException.class,
                () -> command.handleCommand(arguments(true, "invalid"), manager(calls, null), writer));
        assertEquals(0, calls.get());
    }

    @Test
    void uncertainFailureHasAnActionableHintButNeverLeaksTheBackendError() {
        final var calls = new AtomicInteger();
        final var output = new AtomicReference<Object>();
        final var error = assertThrows(IOErrorException.class,
                () -> new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                        manager(calls, new IOException("Sensitive response: " + SECRET)), (JsonWriter) output::set));
        assertTrue(error.getMessage().contains("SAME operation id"));
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
        assertNull(output.get());
        assertEquals(1, calls.get());
    }

    @Test
    void unsupportedAccountsAndLinkedDevicesAreUserErrors() {
        final var output = new AtomicReference<Object>();
        assertThrows(UserErrorException.class,
                () -> new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                        manager(new AtomicInteger(), new NotPrimaryDeviceException()), (JsonWriter) output::set));
        assertThrows(UserErrorException.class,
                () -> new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                        manager(new AtomicInteger(), new UnsupportedRecoveryKeyRotationException("Unsupported")),
                        (JsonWriter) output::set));
        assertNull(output.get());
    }

    @Test
    void unexpectedBackendFailureDoesNotLeakRecoveryMaterial() {
        final var calls = new AtomicInteger();
        final var output = new AtomicReference<Object>();
        final var error = assertThrows(IOErrorException.class,
                () -> new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                        manager(calls, new IllegalStateException("Sensitive response: " + SECRET)),
                        (JsonWriter) output::set));
        assertNull(error.getCause());
        assertFalse(error.toString().contains(SECRET));
        assertNull(output.get());
        assertEquals(1, calls.get());
    }

    @Test
    void safePhaseAndReasonReachTheCallerThroughTheStandardCliError() {
        final var output = new AtomicReference<Object>();
        final var failure = new RecoveryKeyRotationException(Phase.CHECK_MFA,
                new IOException(SECRET));
        final var error = assertThrows(IOErrorException.class,
                () -> new RotateRecoveryKeyCommand().handleCommand(arguments(true, OPERATION),
                        manager(new AtomicInteger(), failure), (JsonWriter) output::set));
        assertTrue(error.getMessage().contains("CHECK_MFA"));
        assertTrue(error.getMessage().contains("IOException"));
        assertTrue(error.getMessage().contains("SAME operation id"));
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
        assertNull(output.get());
    }

    @Test
    void supportsPlainAndJsonOutputButIsNotADaemonRpcCommand() {
        final var command = new RotateRecoveryKeyCommand();
        assertEquals("rotateRecoveryKey", command.getName());
        assertTrue(command.getSupportedOutputTypes().contains(OutputType.PLAIN_TEXT));
        assertTrue(command.getSupportedOutputTypes().contains(OutputType.JSON));
        assertFalse(command instanceof JsonRpcLocalCommand);
    }

    private static Namespace arguments(final boolean noBackups, final String operationId) {
        return new Namespace(Map.of("confirm-no-backups", noBackups, "operation-id", operationId));
    }

    private static Manager manager(final AtomicInteger calls, final Exception failure) {
        return (Manager) Proxy.newProxyInstance(Manager.class.getClassLoader(),
                new Class<?>[]{Manager.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("rotateRecoveryKey")) {
                        throw new AssertionError("Unexpected manager call: " + method.getName());
                    }
                    calls.incrementAndGet();
                    assertEquals(UUID.fromString(OPERATION), args[0]);
                    if (failure != null) {
                        throw failure;
                    }
                    return SECRET;
                });
    }
}
