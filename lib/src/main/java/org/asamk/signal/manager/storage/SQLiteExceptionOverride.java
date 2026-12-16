package org.asamk.signal.manager.storage;

import com.zaxxer.hikari.SQLExceptionOverride;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.sql.SQLException;

public class SQLiteExceptionOverride implements SQLExceptionOverride {
    @java.lang.Override
    public SQLExceptionOverride.Override adjudicate(final SQLException exception) {
        if (exception instanceof SQLiteException sqliteException) {
            final var resultCode = sqliteException.getResultCode();
            if (resultCode == SQLiteErrorCode.SQLITE_BUSY
                    || resultCode == SQLiteErrorCode.SQLITE_LOCKED
                    || resultCode == SQLiteErrorCode.SQLITE_ERROR
                    || resultCode == SQLiteErrorCode.SQLITE_MISUSE) {
                // sqlite-jdbc can leave broken transaction state after a failed transaction operation.
                // Evict the pool entry instead of allowing the connection to be reused.
                // See https://github.com/xerial/sqlite-jdbc/issues/1530
                return SQLExceptionOverride.Override.MUST_EVICT;
            }
        }
        return SQLExceptionOverride.Override.CONTINUE_EVICT;
    }
}
