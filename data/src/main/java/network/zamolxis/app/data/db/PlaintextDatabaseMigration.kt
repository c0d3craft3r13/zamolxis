package network.zamolxis.app.data.db

import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/**
 * Converts an existing unencrypted database to an encrypted one.
 *
 * Installs that predate encryption have a plain SQLite file on disk. SQLCipher
 * cannot open it with a key, and there is no in-place switch — the contents have to
 * be copied into a new, keyed database via `sqlcipher_export`. This runs once,
 * before Room opens anything, and does nothing on installs that are already
 * encrypted or have no database yet. Used for the message database and for the
 * interface database, which holds IFAC passphrases — nothing here is specific to
 * either.
 *
 * Both processes of this app can reach this code, so the caller runs it inside
 * [DatabaseKeyStore.withPassphrase]: the conversion is serialised on the same file
 * lock that guards the passphrase. Two conversions at once would use side files of
 * the same names and each would move its own result over the other's.
 *
 * What happens if the process dies partway through is the rest of the design:
 *
 *  1. Export into a side file and check the copy is whole. Dying here leaves the
 *     original untouched; the next open sees a plaintext database again and retries.
 *  2. Delete the checkpointed WAL and shared-memory files of the plaintext database
 *     — leaving them beside an encrypted file of the same name is how you corrupt
 *     both. Done before anything is moved, so a failure here costs nothing.
 *  3. Move the original aside to a backup name.
 *  4. Move the encrypted file into place.
 *  5. Delete the backup.
 *
 * The only window where no database sits at its own path is between 3 and 4, and
 * [restoreInterruptedMigration] closes it: a backup with no database beside it is
 * moved back on the next open.
 */
object PlaintextDatabaseMigration {
    private const val TAG = "Zamolxis/DB"

    /**
     * The 16-byte magic every unencrypted SQLite file starts with: the string
     * "SQLite format 3" and a terminating zero byte.
     */
    private val SQLITE_MAGIC = "SQLite format 3".toByteArray(Charsets.US_ASCII) + 0.toByte()

    private const val EXPORT_SUFFIX = ".encrypting"
    private const val BACKUP_SUFFIX = ".plaintext-backup"

    /** What [restoreInterruptedMigration] found, and what it did about it. */
    enum class Restore {
        /** No backup beside the database: no migration was interrupted. */
        NOTHING_TO_DO,

        /** A database was in place, so the backup was left over from a finished move. */
        STALE_BACKUP_REMOVED,

        /** The backup held the only copy and was moved back. */
        RESTORED,

        /** The backup holds the only copy and could not be moved back. */
        FAILED,
    }

    /**
     * True if [file] is an unencrypted SQLite database.
     *
     * An encrypted database has no readable header — its first page is ciphertext —
     * so the magic is exactly what tells the two apart. A file too short to hold the
     * magic is not a database worth converting either way.
     */
    fun isPlaintextSqlite(file: File): Boolean {
        if (!file.isFile || file.length() < SQLITE_MAGIC.size) return false
        val header = ByteArray(SQLITE_MAGIC.size)
        file.inputStream().use { stream ->
            if (stream.read(header) != header.size) return false
        }
        return header.contentEquals(SQLITE_MAGIC)
    }

    /**
     * Put back a database that was moved aside by an interrupted migration.
     *
     * The four outcomes are told apart on purpose. This used to answer with a
     * boolean, where false meant both "nothing was interrupted" and "the only copy
     * of the database could not be put back" — and the caller, reading one as the
     * other, went on to let Room create an empty database while the history sat in
     * a backup that the next open would delete as stale.
     */
    fun restoreInterruptedMigration(databaseFile: File): Restore {
        val backup = File(databaseFile.path + BACKUP_SUFFIX)
        if (!backup.exists()) return Restore.NOTHING_TO_DO

        if (databaseFile.exists()) {
            // The move completed and only the cleanup didn't. Whatever is at the
            // database path now is the current database; the backup is stale.
            if (!backup.delete()) Log.w(TAG, "Could not delete a stale migration backup")
            return Restore.STALE_BACKUP_REMOVED
        }

        Log.w(TAG, "Restoring database left behind by an interrupted encryption migration")
        return if (backup.renameTo(databaseFile)) Restore.RESTORED else Restore.FAILED
    }

    /**
     * Encrypt [databaseFile] in place under [passphrase] if it is still plaintext.
     *
     * Call inside [DatabaseKeyStore.withPassphrase], so the other process cannot be
     * converting the same file.
     *
     * @return true if a database was converted.
     * @throws IllegalStateException if the database cannot be left in a state worth
     *   opening. Failing the open is the point: the alternative is Room creating an
     *   empty database over a history that is still on disk, and the next start
     *   deleting that history as a leftover. A crash here is retried on the next
     *   start, with the data still there.
     */
    fun migrateIfNeeded(
        databaseFile: File,
        passphrase: ByteArray,
    ): Boolean {
        check(restoreInterruptedMigration(databaseFile) != Restore.FAILED) {
            "An interrupted migration left the only copy of ${databaseFile.name} in a backup " +
                "that could not be moved back"
        }
        if (!isPlaintextSqlite(databaseFile)) return false

        Log.i(TAG, "Encrypting the existing database ${databaseFile.name}")
        val exported = File(databaseFile.path + EXPORT_SUFFIX)
        // A leftover from an attempt that died mid-export is half a database. It has
        // to go before this one starts, or the export lands in someone else's file.
        check(!exported.exists() || exported.delete()) {
            "Could not remove a leftover export at ${exported.name}"
        }

        exportToEncrypted(databaseFile, exported, passphrase)
        installExported(databaseFile, exported)

        Log.i(TAG, "Database ${databaseFile.name} encrypted")
        return true
    }

    /**
     * Move the verified export over the original, keeping a copy until it is in place.
     */
    private fun installExported(
        databaseFile: File,
        exported: File,
    ) {
        // The WAL and shared-memory files belong to the plaintext database and were
        // checkpointed into it before the export. Removing them while that database
        // is still at its own path means a failure here costs nothing.
        deleteSidecar(File(databaseFile.path + "-wal"))
        deleteSidecar(File(databaseFile.path + "-shm"))

        val backup = File(databaseFile.path + BACKUP_SUFFIX)
        check(databaseFile.renameTo(backup)) { "Could not move the plaintext database aside" }

        if (!exported.renameTo(databaseFile)) {
            // Put the original back rather than leave no database at all.
            backup.renameTo(databaseFile)
            error("Could not move the encrypted database into place")
        }

        if (!backup.delete()) {
            // Harmless: the next open sees a database beside it and clears it.
            Log.w(TAG, "Could not delete the plaintext backup of ${databaseFile.name}")
        }
    }

    /** Remove a journal file of the plaintext database, or fail loudly. */
    private fun deleteSidecar(file: File) {
        check(!file.exists() || file.delete()) {
            "Could not delete ${file.name}; it belongs to the plaintext database and would " +
                "corrupt the encrypted one beside it"
        }
    }

    private fun exportToEncrypted(
        plaintextFile: File,
        encryptedFile: File,
        passphrase: ByteArray,
    ) {
        SqlCipherNative.ensureLoaded()
        // SQLCipher's ATTACH cannot create a missing file on Android — the VFS
        // open() fails with ENOENT even when the parent directory exists
        // (sqlcipher/android-database-sqlcipher#259). Create the empty file first.
        if (!encryptedFile.exists()) encryptedFile.createNewFile()
        val plaintext =
            SQLiteDatabase.openDatabase(
                plaintextFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
        try {
            // Fold the write-ahead log into the database file before copying out of
            // it, so the journal files left behind are empty and safe to delete. The
            // first column is SQLite's busy flag: anything but zero means frames
            // stayed in the log, and the copy would be missing them.
            plaintext.rawQuery("PRAGMA main.wal_checkpoint(TRUNCATE)", null).use { cursor ->
                check(cursor.moveToFirst() && cursor.getInt(0) == 0) {
                    "Could not checkpoint the write-ahead log of ${plaintextFile.name}"
                }
            }
            // The passphrase binds as a blob, the same shape SupportOpenHelperFactory
            // hands to SQLCipher when it opens the result — pass it any other way and
            // the database ends up encrypted under a key nothing can reopen.
            plaintext.execSQL(
                "ATTACH DATABASE ? AS encrypted KEY ?",
                arrayOf<Any>(encryptedFile.absolutePath, passphrase),
            )
            plaintext.rawQuery("SELECT sqlcipher_export('encrypted')", null).use { cursor ->
                check(cursor.moveToFirst()) { "sqlcipher_export returned nothing" }
            }
            // sqlcipher_export copies schema and rows, not the user_version Room reads
            // to decide which migrations to run. Without this the fresh database looks
            // like version 0 and Room tries to build the schema from scratch.
            plaintext.execSQL("PRAGMA encrypted.user_version = ${plaintext.version}")
            verifyExport(plaintext)
            plaintext.execSQL("DETACH DATABASE encrypted")
        } finally {
            plaintext.close()
        }
    }

    /**
     * Check the copy while it is still attached and the original still exists.
     *
     * Nothing downstream can tell a whole copy from a truncated one: the original is
     * deleted next, and a short export opens and reads as a database with fewer
     * tables in it. These three are what SQLite can answer about a copy it has just
     * made, and they are cheap next to losing the history.
     */
    private fun verifyExport(plaintext: SQLiteDatabase) {
        val integrity = queryFirst(plaintext, "PRAGMA encrypted.integrity_check")
        check(integrity == "ok") { "The encrypted copy failed its integrity check: $integrity" }

        val version = queryFirst(plaintext, "PRAGMA encrypted.user_version")
        check(version == plaintext.version.toString()) {
            "The encrypted copy is at schema version $version, expected ${plaintext.version}"
        }

        // User tables only. Counting everything in sqlite_master would also count
        // the indexes SQLite creates for itself, and a difference there is not a
        // reason to refuse a copy — while a false alarm here means every upgrade
        // from a plaintext install crashes on start instead of migrating.
        val tables = "SELECT count(*) FROM %s.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%%'"
        val copied = queryFirst(plaintext, tables.format("encrypted"))
        val original = queryFirst(plaintext, tables.format("main"))
        check(copied == original) {
            "The encrypted copy holds $copied tables, the original $original"
        }
    }

    /** The first column of the first row, as text, or null if there is no row. */
    private fun queryFirst(
        database: SQLiteDatabase,
        sql: String,
    ): String? =
        database.rawQuery(sql, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
}
