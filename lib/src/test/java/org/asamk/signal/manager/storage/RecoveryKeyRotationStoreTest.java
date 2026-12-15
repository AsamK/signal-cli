package org.asamk.signal.manager.storage;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.asamk.signal.manager.storage.RecoveryKeyRotationStore.Stage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.signal.core.models.AccountEntropyPool;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecoveryKeyRotationStoreTest {

    @TempDir
    Path directory;

    @Test
    void persistsBothKeysBeforeReturningPreparedOperation() throws Exception {
        final var operationId = UUID.randomUUID();
        final var current = AccountEntropyPool.Companion.generate();
        String candidate;
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            assertNull(store.get());
            final var rotation = store.begin(operationId, current, "{}");
            candidate = rotation.nextEntropyPool();
            assertEquals(Stage.PREPARED, rotation.stage());
            assertEquals(current.getValue(), rotation.previousEntropyPool());
            assertNotEquals(current.getValue(), candidate);
            assertTrue(AccountEntropyPool.Companion.isFullyValid(candidate));
        }
        try (final var database = database()) {
            final var rotation = new RecoveryKeyRotationStore(database).get();
            assertNotNull(rotation);
            assertEquals(operationId, rotation.operationId());
            assertEquals(current.getValue(), rotation.previousEntropyPool());
            assertEquals(candidate, rotation.nextEntropyPool());
        }
    }

    @Test
    void retriesNeverGenerateAnotherKeyOrReplaceAnUnfinishedOperation() throws Exception {
        final var operationId = UUID.randomUUID();
        final var current = AccountEntropyPool.Companion.generate();
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            final var rotation = store.begin(operationId, current, "{}");
            for (final var stage : Stage.values()) {
                if (stage != Stage.PREPARED) {
                    store.advance(operationId, stage);
                }
                assertEquals(rotation.nextEntropyPool(), store.begin(operationId, current, "{}").nextEntropyPool());
                if (stage != Stage.COMPLETE) {
                    assertThrows(IOException.class, () -> store.begin(UUID.randomUUID(), current, "{}"));
                }
            }
        }
    }

    @Test
    void completionDropsThePreviousKeyAndPermitsAnExplicitNewRotation() throws Exception {
        final var operationId = UUID.randomUUID();
        final var current = AccountEntropyPool.Companion.generate();
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            final var first = store.begin(operationId, current, "{}");
            store.advance(operationId, Stage.ACTIVE);
            store.advance(operationId, Stage.SERVER_UPDATED);
            final var completed = store.advance(operationId, Stage.COMPLETE);
            assertNull(completed.previousEntropyPool());
            assertNull(completed.accountSnapshot());
            assertEquals(first.nextEntropyPool(), completed.nextEntropyPool());
            final var next = store.begin(UUID.randomUUID(), new AccountEntropyPool(completed.nextEntropyPool()), "{}");
            assertEquals(completed.nextEntropyPool(), next.previousEntropyPool());
            assertNotEquals(completed.nextEntropyPool(), next.nextEntropyPool());
        }
    }

    @Test
    void stagesCannotBeSkippedReversedOrAdvancedForAnotherOperation() throws Exception {
        final var operationId = UUID.randomUUID();
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            store.begin(operationId, AccountEntropyPool.Companion.generate(), "{}");
            assertThrows(IOException.class, () -> store.advance(operationId, Stage.SERVER_UPDATED));
            assertThrows(IOException.class, () -> store.advance(UUID.randomUUID(), Stage.ACTIVE));
            store.advance(operationId, Stage.ACTIVE);
            assertThrows(IOException.class, () -> store.advance(operationId, Stage.PREPARED));
            assertEquals(Stage.ACTIVE, store.get().stage());
        }
    }

    @Test
    void corruptStateIsNotSilentlyReplacedAndErrorsDoNotContainSecrets() throws Exception {
        final var secret = AccountEntropyPool.Companion.generate().getValue();
        final var corrupt = "{\"nextEntropyPool\":\"" + secret + "\",\"stage\":\"UNKNOWN\"}";
        try (final var database = database()) {
            try (final var connection = database.getConnection();
                 final var statement = connection.prepareStatement("INSERT INTO key_value(key, value) VALUES (?, ?)")) {
                statement.setString(1, "recovery-key-rotation");
                statement.setString(2, corrupt);
                statement.executeUpdate();
            }
            final var store = new RecoveryKeyRotationStore(database);
            final var error = assertThrows(IOException.class, store::get);
            assertFalse(error.toString().contains(secret));
            assertNull(error.getCause());
            assertThrows(IOException.class,
                    () -> store.begin(UUID.randomUUID(), AccountEntropyPool.Companion.generate(), "{}"));
        }
    }

    @Test
    void stateToStringDoesNotExposeEitherKey() throws Exception {
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            final var rotation = store.begin(UUID.randomUUID(), AccountEntropyPool.Companion.generate(), "{}");
            assertFalse(rotation.toString().contains(rotation.previousEntropyPool()));
            assertFalse(rotation.toString().contains(rotation.nextEntropyPool()));
        }
    }

    @Test
    void olderCompletedOperationCannotStartAnotherRotation() throws Exception {
        final var firstId = UUID.randomUUID();
        final var secondId = UUID.randomUUID();
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            var rotation = store.begin(firstId, AccountEntropyPool.Companion.generate(), "{}");
            for (final var stage : new Stage[]{Stage.ACTIVE, Stage.SERVER_UPDATED, Stage.COMPLETE}) {
                rotation = store.advance(firstId, stage);
            }
            rotation = store.begin(secondId, new AccountEntropyPool(rotation.nextEntropyPool()), "{}");
            for (final var stage : new Stage[]{Stage.ACTIVE, Stage.SERVER_UPDATED, Stage.COMPLETE}) {
                rotation = store.advance(secondId, stage);
            }
            final var current = new AccountEntropyPool(rotation.nextEntropyPool());
            assertThrows(IOException.class, () -> store.begin(firstId, current, "{}"));
            assertEquals(rotation, store.get());
        }
    }

    @Test
    void malformedJournalVariantsFailClosedWithoutLeakingOrOverwriting() throws Exception {
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            final var valid = store.begin(UUID.randomUUID(), AccountEntropyPool.Companion.generate(), "{}");
            final var mapper = JsonMapper.builder().build();
            final var json = mapper.writeValueAsString(valid);
            final var invalidStates = new String[]{
                    json + " {}",
                    json.replace("\"stage\":\"PREPARED\"", "\"stage\":[]"),
                    json.replace("\"stage\":\"PREPARED\"", "\"stage\":\"COMPLETE\""),
                    json.replace("\"accountSnapshot\":\"{}\"", "\"accountSnapshot\":\"[]\""),
                    json.replace(valid.nextEntropyPool(), "invalid"),
                    json.substring(0, json.length() - 1) + ",\"stage\":\"ACTIVE\"}",
                    "null"
            };
            for (final var invalid : invalidStates) {
                try (final var connection = database.getConnection();
                     final var statement = connection.prepareStatement(
                             "UPDATE key_value SET value = ? WHERE key = ?")) {
                    statement.setString(1, invalid);
                    statement.setString(2, "recovery-key-rotation");
                    statement.executeUpdate();
                }
                final var error = assertThrows(IOException.class, store::get);
                assertNull(error.getCause());
                assertFalse(error.toString().contains(valid.nextEntropyPool()));
                assertFalse(error.toString().contains(valid.previousEntropyPool()));
                assertThrows(IOException.class,
                        () -> store.begin(UUID.randomUUID(), AccountEntropyPool.Companion.generate(), "{}"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0", "1", "2", "3", "-1", "2147483648", "1.0", "1e0",
            "\"0\"", "\"1\"", "\"2\"", "\"3\"", "true", "false", "null", "[]", "{}",
            "\"prepared\"", "\"PREPARED \"", "\" ACTIVE\""
    })
    void stageMustBeAnExactEnumNameRatherThanAnOrdinalOrCoercedValue(final String token) throws Exception {
        try (final var database = database()) {
            final var store = new RecoveryKeyRotationStore(database);
            final var valid = store.begin(UUID.randomUUID(), AccountEntropyPool.Companion.generate(), "{}");
            final var mapper = JsonMapper.builder().build();
            final ObjectNode object = mapper.valueToTree(valid);
            object.set("stage", mapper.readTree(token));
            if (token.equals("3") || token.equals("\"3\"")) {
                object.putNull("previousEntropyPool");
                object.putNull("accountSnapshot");
            }
            final var invalid = mapper.writeValueAsString(object);
            try (final var connection = database.getConnection();
                 final var statement = connection.prepareStatement("UPDATE key_value SET value = ? WHERE key = ?")) {
                statement.setString(1, invalid);
                statement.setString(2, "recovery-key-rotation");
                statement.executeUpdate();
            }
            final var error = assertThrows(IOException.class, store::get);
            assertNull(error.getCause());
            assertFalse(error.toString().contains(valid.nextEntropyPool()));
            assertFalse(error.toString().contains(valid.previousEntropyPool()));
            assertThrows(IOException.class,
                    () -> store.begin(valid.operationId(), AccountEntropyPool.Companion.generate(), "{}"));
            assertThrows(IOException.class, () -> store.advance(valid.operationId(), Stage.SERVER_UPDATED));
            try (final var connection = database.getConnection();
                 final var statement = connection.prepareStatement("SELECT value FROM key_value WHERE key = ?")) {
                statement.setString(1, "recovery-key-rotation");
                try (final var result = statement.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals(invalid, result.getString(1));
                }
            }
        }
    }

    private AccountDatabase database() throws Exception {
        return AccountDatabase.init(directory.resolve("account.db").toFile());
    }
}
