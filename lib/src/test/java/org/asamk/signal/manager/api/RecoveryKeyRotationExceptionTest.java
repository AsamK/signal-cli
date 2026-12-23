package org.asamk.signal.manager.api;

import org.asamk.signal.manager.api.RecoveryKeyRotationException.Phase;
import org.junit.jupiter.api.Test;
import org.signal.network.api.RegistrationApiV2;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveryKeyRotationExceptionTest {

    private static final String SECRET = "a".repeat(64);

    @Test
    void ioMessagesAndNestedCausesAreNotRetained() {
        final var error = new RecoveryKeyRotationException(Phase.READ_STORAGE,
                new IOException(SECRET, new IOException(SECRET)));
        assertEquals(Phase.READ_STORAGE, error.getPhase());
        assertEquals("IOException", error.getReason());
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
    }

    @Test
    void httpStatusIsPreservedWithoutTheResponseBodyOrMessage() {
        final var error = new RecoveryKeyRotationException(Phase.CHECK_MFA,
                new NonSuccessfulResponseCodeException(429, SECRET, SECRET));
        assertTrue(error.getMessage().contains("HTTP 429"));
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
    }

    @Test
    void typedServerReasonIsPreservedWithoutItsPayload() {
        final var error = new RecoveryKeyRotationException(Phase.UPDATE_SERVER,
                new BadRequestException(new RegistrationApiV2.RegisterAccountError.InvalidRequest(SECRET)));
        assertTrue(error.getMessage().contains("InvalidRequest"));
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
    }

    @Test
    void runtimeFailuresAreDescribedWithoutTheirMessages() {
        final var error = new RecoveryKeyRotationException(Phase.PREPARE_JOURNAL,
                new IllegalArgumentException(SECRET));
        assertEquals("IllegalArgumentException", error.getReason());
        assertFalse(error.toString().contains(SECRET));
        assertNull(error.getCause());
    }
}
