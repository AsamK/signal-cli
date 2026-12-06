package org.asamk.signal.manager.storage;

import com.zaxxer.hikari.HikariDataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConfig;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class DatabaseTest {

    @TempDir
    Path directory;

    @Test
    void failedBeginEvictsConnectionAndNextTransactionRollbackIsEffective() throws Exception {
        final var databaseFile = directory.resolve("test.db").toFile();
        try (HikariDataSource dataSource = Database.getHikariDataSource(databaseFile.getAbsolutePath(), 100)) {
            try (final var connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                connection.createStatement().execute("CREATE TABLE t (n INTEGER)");
                connection.commit();
            }

            final var sqliteConfig = new SQLiteConfig();
            sqliteConfig.setBusyTimeout(100);
            sqliteConfig.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            final var url = "jdbc:sqlite:" + databaseFile.getAbsolutePath()
                    + "?foreign_keys=ON&journal_mode=wal";

            try (final var competingConnection = DriverManager.getConnection(url, sqliteConfig.toProperties())) {
                competingConnection.setAutoCommit(false);
                competingConnection.createStatement().execute("INSERT INTO t VALUES (0)");

                try (final var connection = dataSource.getConnection()) {
                    assertThrows(SQLException.class, () -> connection.setAutoCommit(false));
                }
            }

            try (final var connection = dataSource.getConnection()) {
                assertDoesNotThrow(() -> connection.setAutoCommit(false));
                assertDoesNotThrow(() -> {
                    connection.createStatement().execute("INSERT INTO t VALUES (1)");
                    connection.createStatement().execute("INSERT INTO t VALUES (2)");
                    connection.rollback();
                });
            }

            try (final var connection = dataSource.getConnection();
                 final var result = connection.createStatement().executeQuery("SELECT COUNT(*) FROM t")) {
                result.next();
                assertEquals(0, result.getInt(1));
            }
        }
    }
}
