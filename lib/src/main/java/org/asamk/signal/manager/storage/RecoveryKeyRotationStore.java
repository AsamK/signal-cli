package org.asamk.signal.manager.storage;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import org.signal.core.models.AccountEntropyPool;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Retains recovery material until an interrupted rotation can be resumed.
 * No network operation may precede the commit that creates this journal entry.
 */
public final class RecoveryKeyRotationStore {

    private static final String KEY = "recovery-key-rotation";
    private static final JsonMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .build();

    private final AccountDatabase database;

    public RecoveryKeyRotationStore(final AccountDatabase database) {
        this.database = database;
    }

    public enum Stage {
        PREPARED,
        ACTIVE,
        SERVER_UPDATED,
        COMPLETE
    }

    public record Rotation(
            UUID operationId,
            String previousEntropyPool,
            String nextEntropyPool,
            String accountSnapshot,
            Stage stage
    ) {

        public Rotation {
            if (operationId == null || stage == null || !validEntropyPool(nextEntropyPool)
                    || (stage != Stage.COMPLETE && !validEntropyPool(previousEntropyPool))
                    || (stage != Stage.COMPLETE && !validSnapshot(accountSnapshot))
                    || (stage == Stage.COMPLETE && (previousEntropyPool != null || accountSnapshot != null))
                    || (previousEntropyPool != null && previousEntropyPool.equals(nextEntropyPool))) {
                throw new IllegalArgumentException("Invalid recovery-key rotation state");
            }
        }

        @Override
        public String toString() {
            return "Rotation[operationId=" + operationId + ", stage=" + stage + "]";
        }
    }

    public Rotation get() throws IOException {
        try (final var connection = database.getConnection()) {
            return read(connection);
        } catch (SQLException e) {
            throw new IOException("Failed to read recovery-key rotation state");
        }
    }

    public Rotation begin(final UUID operationId, final AccountEntropyPool current, final String snapshot)
            throws IOException {
        if (operationId == null || current == null) {
            throw new IllegalArgumentException("A rotation identifier and current recovery key are required");
        }
        try (final var connection = database.getConnection()) {
            beginTransaction(connection);
            final var existing = read(connection);
            if (existing != null && existing.operationId().equals(operationId)) {
                connection.commit();
                return existing;
            }
            if (existing != null && existing.stage() != Stage.COMPLETE) {
                throw new IOException("A recovery-key rotation is pending; resume the existing operation");
            }
            if (wasCompleted(connection, operationId)) {
                throw new IOException("This recovery-key rotation was already completed and superseded");
            }
            if (existing != null && !existing.nextEntropyPool().equals(current.getValue())) {
                throw new IOException("The account recovery key changed outside the recorded rotation");
            }
            final var rotation = new Rotation(operationId,
                    current.getValue(),
                    AccountEntropyPool.Companion.generate().getValue(),
                    snapshot,
                    Stage.PREPARED);
            write(connection, rotation);
            connection.commit();
            return rotation;
        } catch (SQLException e) {
            throw new IOException("Failed to persist recovery-key rotation state");
        }
    }

    public Rotation advance(final UUID operationId, final Stage next) throws IOException {
        if (operationId == null || next == null) {
            throw new IllegalArgumentException("A rotation identifier and stage are required");
        }
        try (final var connection = database.getConnection()) {
            beginTransaction(connection);
            final var existing = read(connection);
            if (existing == null || !existing.operationId().equals(operationId)) {
                throw new IOException("Recovery-key rotation does not match the pending operation");
            }
            if (existing.stage() == next) {
                connection.commit();
                return existing;
            }
            if (next.ordinal() != existing.stage().ordinal() + 1) {
                throw new IOException("Invalid recovery-key rotation transition");
            }
            final var updated = new Rotation(operationId,
                    next == Stage.COMPLETE ? null : existing.previousEntropyPool(),
                    existing.nextEntropyPool(),
                    next == Stage.COMPLETE ? null : existing.accountSnapshot(),
                    next);
            if (next == Stage.COMPLETE) {
                try (final var statement = connection.prepareStatement(
                        "INSERT INTO key_value (key, value) VALUES (?, ?)")) {
                    statement.setString(1, KEY + "-completed-" + operationId);
                    statement.setString(2, "complete");
                    statement.executeUpdate();
                }
            }
            write(connection, updated);
            connection.commit();
            return updated;
        } catch (SQLException e) {
            throw new IOException("Failed to persist recovery-key rotation state");
        }
    }

    private static void beginTransaction(final Connection connection) throws SQLException {
        // The key must survive a power failure before the server can accept it.
        try (final var statement = connection.createStatement()) {
            statement.execute("PRAGMA synchronous=FULL");
        }
        connection.setAutoCommit(false);
    }

    private static boolean wasCompleted(final Connection connection, final UUID operationId)
            throws SQLException, IOException {
        try (final var statement = connection.prepareStatement("SELECT value FROM key_value WHERE key = ?")) {
            statement.setString(1, KEY + "-completed-" + operationId);
            try (final var result = statement.executeQuery()) {
                if (!result.next()) {
                    return false;
                }
                if (!"complete".equals(result.getString(1))) {
                    throw new IOException("Invalid recovery-key rotation completion marker");
                }
                return true;
            }
        }
    }

    private static Rotation read(final Connection connection) throws SQLException, IOException {
        try (final var statement = connection.prepareStatement("SELECT value FROM key_value WHERE key = ?")) {
            statement.setString(1, KEY);
            try (final var result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                try {
                    final var value = result.getString(1);
                    if (value == null) {
                        throw new IOException("Invalid recovery-key rotation state");
                    }
                    final var node = mapper.readTree(value);
                    final var stage = node == null ? null : node.get("stage");
                    if (stage == null || !stage.isTextual()) {
                        throw new IOException("Invalid recovery-key rotation state");
                    }
                    // Reject ordinal strings and whitespace coercion before binding the enum.
                    Stage.valueOf(stage.textValue());
                    return mapper.treeToValue(node, Rotation.class);
                } catch (IllegalArgumentException | IOException e) {
                    // JSON exceptions can quote the secret-bearing input. Never propagate them.
                    throw new IOException("Invalid recovery-key rotation state");
                }
            }
        }
    }

    private static void write(final Connection connection, final Rotation rotation) throws SQLException, IOException {
        try (final var statement = connection.prepareStatement(
                "INSERT INTO key_value (key, value) VALUES (?, ?) "
                        + "ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
            statement.setString(1, KEY);
            statement.setString(2, mapper.writeValueAsString(rotation));
            statement.executeUpdate();
        }
    }

    private static boolean validEntropyPool(final String value) {
        return value != null && AccountEntropyPool.Companion.isFullyValid(value)
                && new AccountEntropyPool(value).getValue().equals(value);
    }

    private static boolean validSnapshot(final String snapshot) {
        if (snapshot == null) {
            return false;
        }
        try {
            return mapper.readTree(snapshot).isObject();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
