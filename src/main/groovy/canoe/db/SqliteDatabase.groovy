/*
 * File: src/main/groovy/canoe/db/SqliteDatabase.groovy
 * Purpose: Manages SQLite JDBC connections with WAL journaling, enforced foreign-key
 *          cascades, and 3-second busy timeout for concurrent virtual-thread access.
 */
package canoe.db

import groovy.sql.Sql
import java.sql.Connection
import java.sql.DriverManager

class SqliteDatabase {
    final File dbFile

    /**
     * Constructs a SqliteDatabase bound to the supplied .canoe/canoe.sqlite file path.
     * Inputs: dbFile (File target SQLite database location).
     * Output: Initialized SqliteDatabase manager.
     */
    SqliteDatabase(File dbFile) {
        this.dbFile = dbFile.canonicalFile
        this.dbFile.parentFile?.mkdirs()
    }

    /**
     * Opens a configured groovy.sql.Sql connection, applies mandatory SQLite pragmas, executes work, and closes.
     * Inputs: work (Closure accepting groovy.sql.Sql).
     * Output: Result returned by the closure.
     */
    def <T> T withSql(Closure<T> work) {
        // DriverManager.getConnection opens a native JDBC connection via org.sqlite.JDBC
        // Reserve the writer before a transaction reads its first WAL snapshot.
        // A later upgrade of a stale snapshot fails even with a busy timeout.
        Properties options = new Properties()
        options.setProperty('transaction_mode', 'IMMEDIATE')
        Connection conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.path}", options)
        Sql sql = new Sql(conn)
        try {
            applyPragmas(sql)
            return work.call(sql)
        } finally {
            // Sql.close() closes both the groovy.sql.Sql wrapper and the underlying JDBC Connection
            sql.close()
        }
    }

    /**
     * Executes a multi-statement database unit of work atomically inside a JDBC transaction.
     * Inputs: work (Closure accepting groovy.sql.Sql).
     * Output: Result returned by the closure after commit; rolls back automatically on any Throwable.
     */
    def <T> T withTransaction(Closure<T> work) {
        return withSql { Sql sql ->
            T outcome = null
            // Sql.withTransaction manages setAutoCommit(false), commit(), and rollback() on exception
            sql.withTransaction {
                outcome = work.call(sql)
            }
            return outcome
        }
    }

    /**
     * Configures WAL mode, relational foreign keys, NORMAL fsync durability, and busy timeout on a connection.
     * Inputs: sql (groovy.sql.Sql active session).
     * Output: void.
     */
    private static void applyPragmas(Sql sql) {
        sql.execute('PRAGMA busy_timeout = 3000')
        sql.execute('PRAGMA journal_mode = WAL')
        sql.execute('PRAGMA synchronous = NORMAL')
        sql.execute('PRAGMA foreign_keys = ON')
    }
}
