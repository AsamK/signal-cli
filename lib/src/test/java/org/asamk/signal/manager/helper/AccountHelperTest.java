package org.asamk.signal.manager.helper;

import org.asamk.signal.manager.api.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.signal.libsignal.net.UsernameNotAvailableException;
import org.signal.network.exceptions.NonSuccessfulResponseCodeException;
import org.whispersystems.signalservice.api.push.exceptions.RateLimitException;

import java.io.IOException;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountHelperTest {

    @ParameterizedTest
    @ValueSource(ints = {409, 410})
    void rejectedUsernameIsPermanentError(final int code) {
        assertTrue(AccountHelper.isPermanentReclaimError(new NonSuccessfulResponseCodeException(code)));
    }

    @Test
    void unavailableUsernameIsPermanentError() {
        assertTrue(AccountHelper.isPermanentReclaimError(new BadRequestException(new UsernameNotAvailableException("taken"))));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 422, 500, 503})
    void otherResponsesAreTemporaryErrors(final int code) {
        assertFalse(AccountHelper.isPermanentReclaimError(new NonSuccessfulResponseCodeException(code)));
    }

    @Test
    void rateLimitAndNetworkErrorsAreTemporaryErrors() {
        assertFalse(AccountHelper.isPermanentReclaimError(new RateLimitException(429, "Rate Limited", Optional.empty())));
        assertFalse(AccountHelper.isPermanentReclaimError(new IOException("Connection lost")));
    }
}
