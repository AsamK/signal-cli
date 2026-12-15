package org.asamk.signal.manager.api;

import org.signal.network.exceptions.NonSuccessfulResponseCodeException;

import java.io.IOException;

/** Safe diagnostics without retaining a potentially secret-bearing response or cause. */
public final class RecoveryKeyRotationException extends IOException {

    public enum Phase {
        READ_JOURNAL,
        CHECK_ACCOUNT,
        CHECK_DEVICES,
        CHECK_MFA,
        READ_SNAPSHOT,
        PREPARE_JOURNAL,
        READ_STORAGE,
        SAVE_LOCAL_KEY,
        VALIDATE_LOCAL_KEY,
        COMMIT_JOURNAL,
        UPDATE_SERVER,
        MIGRATE_STORAGE
    }

    private final Phase phase;
    private final String reason;

    public RecoveryKeyRotationException(final Phase phase, final Exception failure) {
        super("Recovery key rotation stopped during " + phase + ": " + safeReason(failure));
        this.phase = phase;
        this.reason = safeReason(failure);
    }

    public Phase getPhase() {
        return phase;
    }

    public String getReason() {
        return reason;
    }

    private static String safeReason(final Exception failure) {
        if (failure instanceof NonSuccessfulResponseCodeException response) {
            return "server returned HTTP " + response.code;
        }
        if (failure instanceof BadRequestException response && response.getError() != null) {
            return "server rejected request (" + response.getError().getClass().getSimpleName() + ")";
        }
        return failure.getClass().getSimpleName();
    }
}
