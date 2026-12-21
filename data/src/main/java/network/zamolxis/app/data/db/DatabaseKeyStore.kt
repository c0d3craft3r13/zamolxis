package network.zamolxis.app.data.db

import network.zamolxis.app.data.crypto.SecretBlobEncryptor
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom

/**
 * Holds the passphrase the message database is encrypted with.
 *
 * The passphrase is 32 random bytes, generated once on first open and stored
 * wrapped by [SecretBlobEncryptor] — that is, encrypted under a hardware-backed
 * Android Keystore key that never leaves the device. Nothing derives it from
 * anything the user types: the `:reticulum` service has to open this database to
 * store messages that arrive while the app is locked or not running at all, so a
 * key that needs a human present is not an option here.
 *
 * Both processes call this, and either may be the first to run after install, so
 * generation is serialised on a file lock rather than a JVM lock — a `synchronized`
 * block in one process says nothing to the other, and two processes each writing a
 * freshly generated passphrase would leave one of them unable to read the database
 * it just wrote.
 */
class DatabaseKeyStore(
    private val filesDir: File,
    private val encryptor: SecretBlobEncryptor,
    private val random: SecureRandom = SecureRandom(),
) {
    companion object {
        /** 256-bit passphrase, matching the AES key size SQLCipher derives. */
        const val PASSPHRASE_LENGTH = 32

        private const val KEY_FILE_NAME = "zamolxis_database.key"
        private const val LOCK_FILE_NAME = "zamolxis_database.key.lock"

        /**
         * Serialises callers inside this process before they reach the file lock.
         *
         * `FileChannel.lock()` is held by the JVM, not by the thread: a second
         * thread here would not wait, it would get an `OverlappingFileLockException`.
         * The file lock keeps the two processes apart; this keeps the threads of one
         * process apart.
         */
        private val PROCESS_LOCK = Any()
    }

    private val keyFile: File get() = File(filesDir, KEY_FILE_NAME)
    private val lockFile: File get() = File(filesDir, LOCK_FILE_NAME)

    /** True once a passphrase exists, i.e. the database is expected to be encrypted. */
    fun exists(): Boolean = keyFile.exists()

    /**
     * Return the passphrase, generating and storing one if this is the first open.
     *
     * @throws network.zamolxis.app.data.crypto.CorruptedKeyException if a stored
     *   passphrase cannot be unwrapped — the Keystore key is gone (restored onto
     *   different hardware, or cleared) and the database it protects cannot be read.
     */
    fun loadOrCreate(): ByteArray =
        withFileLock {
            readExisting() ?: generateAndStore()
        }

    /**
     * Hand the passphrase to [block] without releasing the lock.
     *
     * Preparing a database to be opened — converting one left plaintext by an
     * install that predates encryption — has to be serialised the same way the
     * passphrase is, and against the same other process. Taking the key and then
     * migrating are two steps; between them the other process sees a plaintext
     * file and starts a conversion of its own, into side files of the same names.
     * Both then move their own result into place, and one of them deletes a
     * database the other is still exporting from.
     *
     * Taking the lock twice is not an option: [loadOrCreate] locks the same file,
     * and a second [java.nio.channels.FileLock] on it from this JVM raises
     * `OverlappingFileLockException` rather than waiting. So the work comes in
     * here instead.
     */
    fun <T> withPassphrase(block: (ByteArray) -> T): T =
        withFileLock {
            block(readExisting() ?: generateAndStore())
        }

    /** Forget the passphrase. The database it opened becomes unreadable. */
    fun delete() {
        withFileLock {
            keyFile.delete()
        }
    }

    private fun readExisting(): ByteArray? {
        if (!keyFile.exists()) return null
        val wrapped = keyFile.readBytes()
        if (wrapped.isEmpty()) return null
        val passphrase = encryptor.decryptBlobWithDeviceKey(wrapped)
        // A short or empty passphrase unwraps without error and then opens nothing:
        // SQLCipher would derive a key from whatever it was given and fail on the
        // first read, far from here. Length is the one property this class can
        // still check, and a stored key of the wrong length means the file is not
        // what this class wrote.
        check(passphrase.size == PASSPHRASE_LENGTH) {
            "The stored database passphrase is ${passphrase.size} bytes, expected $PASSPHRASE_LENGTH"
        }
        return passphrase
    }

    private fun generateAndStore(): ByteArray {
        val passphrase = ByteArray(PASSPHRASE_LENGTH).also { random.nextBytes(it) }
        val wrapped = encryptor.encryptBlobWithDeviceKey(passphrase)

        // Write via a temp file and rename: a passphrase file that was half-written
        // when the process died would be indistinguishable from a corrupt one, and
        // would take the database with it.
        //
        // The bytes are forced to disk before the rename, not merely handed to the
        // page cache. Without that, a rename can land while the data behind it has
        // not, and the file that comes back after a power loss is present and empty
        // — which this class reads as "no key yet" and answers by generating a new
        // one, leaving a database nothing can open again. The window is small and
        // the consequence is the whole message history.
        val temp = File(filesDir, "$KEY_FILE_NAME.tmp")
        FileOutputStream(temp).use { out ->
            out.write(wrapped)
            out.flush()
            out.fd.sync()
        }
        // Clear the destination first. Reaching here means any existing file was
        // unusable (absent or empty), and `renameTo` is only defined to replace an
        // existing target on some platforms — it does on Android, it does not on
        // Windows, where the unit tests run.
        keyFile.delete()
        if (!temp.renameTo(keyFile)) {
            temp.delete()
            error("Could not store the database passphrase at ${keyFile.absolutePath}")
        }
        syncDirectory()
        return passphrase
    }

    /**
     * Force the rename itself to disk.
     *
     * Syncing the file makes its contents durable; the directory entry that points
     * at them is a separate write. Best-effort on purpose: this needs a real
     * filesystem, and the unit tests run on a JVM where the call is not available.
     * Failing it is not worth failing the write over — the file sync above already
     * covers the case that loses data silently.
     */
    private fun syncDirectory() {
        runCatching {
            val fd = android.system.Os.open(filesDir.absolutePath, android.system.OsConstants.O_RDONLY, 0)
            try {
                android.system.Os.fsync(fd)
            } finally {
                android.system.Os.close(fd)
            }
        }
    }

    private fun <T> withFileLock(block: () -> T): T =
        synchronized(PROCESS_LOCK) {
            filesDir.mkdirs()
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.use { channel ->
                    val lock = channel.lock()
                    try {
                        block()
                    } finally {
                        lock.release()
                    }
                }
            }
        }
}
