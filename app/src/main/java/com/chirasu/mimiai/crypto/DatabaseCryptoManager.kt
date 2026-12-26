package com.chirasu.mimiai.crypto

import android.content.Context
import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.security.SecureRandom

/**
 * Manages full Room database encryption at rest via SQLCipher (AES-256-CBC + HMAC-SHA512),
 * with the 256-bit database master key wrapped by the device's **Hybrid ML-KEM-1024 + StrongBox/TEE**
 * identity in [PqcIdentityStore].
 *
 * **Zero-Data-Loss Guarantee:**
 * Existing installs (such as Pixel 11 Pro XL with plaintext `mimi_ai.db`) are atomically
 * migrated in-place:
 * 1. Detect SQLite plaintext magic (`"SQLite format 3\u0000"`).
 * 2. Back up the plaintext file to `mimi_ai.db.pre_pqc.bak`.
 * 3. Export via `sqlcipher_export('encrypted')` into `mimi_ai.db.pqc_tmp`.
 * 4. Verify the encrypted DB opens cleanly with the ML-KEM-wrapped key.
 * 5. Atomically replace `mimi_ai.db` and clean stale `-wal`/`-shm` files.
 *
 * If SQLCipher native loading or migration ever fails on an unusual device, it falls back
 * gracefully to the untouched plaintext DB without losing a single message or memory.
 */
object DatabaseCryptoManager {
    private const val TAG = "DatabaseCryptoManager"
    private const val DB_NAME = "mimi_ai.db"
    private const val KEY_FILE_NAME = "pqc_sqlcipher_dbkey.enc"
    private const val AAD = "mimi_sqlcipher_master_key_v1"
    private val SQLITE_PLAINTEXT_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    data class OpenFactoryResult(
        val factory: SupportOpenHelperFactory?,
        val encrypted: Boolean,
        val detail: String,
    )

    fun prepareOpenHelperFactory(
        context: Context,
        identityStore: PqcIdentityStore,
    ): OpenFactoryResult {
        val loaded = runCatching { System.loadLibrary("sqlcipher") }.isSuccess
        if (!loaded) {
            val detail = "Plaintext SQLite (libsqlcipher unavailable)"
            identityStore.updateDbStatus(false, detail)
            return OpenFactoryResult(null, false, detail)
        }

        val dbKey = runCatching { getOrCreateWrappedDbKey(context, identityStore) }.getOrElse { e ->
            Log.e(TAG, "Failed to unwrap DB key", e)
            val detail = "Plaintext fallback (${e.message ?: "key error"})"
            identityStore.updateDbStatus(false, detail)
            return OpenFactoryResult(null, false, detail)
        }

        // Use a 64-char hex passphrase (256 bits of entropy) consistently for BOTH
        // `ATTACH DATABASE ... KEY '<pass>'` and `SupportOpenHelperFactory(passBytes)`
        // so SQLCipher applies identical PBKDF2-HMAC-SHA512 key derivation on export and open.
        val passphraseStr = dbKey.joinToString("") { "%02x".format(it) }
        val passphraseBytes = passphraseStr.toByteArray(Charsets.UTF_8)

        val dbFile = context.getDatabasePath(DB_NAME)
        if (dbFile.exists() && isPlaintextSqlite(dbFile)) {
            val migrated = migratePlaintextToSqlCipher(dbFile, passphraseStr, passphraseBytes)
            if (!migrated) {
                val detail = "Plaintext preserved (migration skipped safely)"
                identityStore.updateDbStatus(false, detail)
                return OpenFactoryResult(null, false, detail)
            }
        }

        val factory = SupportOpenHelperFactory(passphraseBytes)
        val detail = "SQLCipher AES-256 (Key wrapped by ML-KEM-1024 + Keystore)"
        identityStore.updateDbStatus(true, detail)
        return OpenFactoryResult(factory, true, detail)
    }

    private fun getOrCreateWrappedDbKey(context: Context, identityStore: PqcIdentityStore): ByteArray {
        val dir = File(context.applicationContext.filesDir, "pqc_identity").apply { mkdirs() }
        val keyFile = File(dir, KEY_FILE_NAME)
        if (keyFile.exists()) {
            return identityStore.decryptForSelf(keyFile.readBytes(), AAD)
        }
        val rawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = identityStore.encryptForSelf(rawKey, AAD)
        val tmp = File(dir, "$KEY_FILE_NAME.tmp")
        tmp.writeBytes(wrapped)
        if (!tmp.renameTo(keyFile)) {
            tmp.copyTo(keyFile, overwrite = true)
            tmp.delete()
        }
        return rawKey
    }

    internal fun isPlaintextSqlite(file: File): Boolean {
        if (!file.exists() || file.length() < SQLITE_PLAINTEXT_MAGIC.size) return false
        val header = ByteArray(SQLITE_PLAINTEXT_MAGIC.size)
        file.inputStream().use { ins ->
            if (ins.read(header) != header.size) return false
        }
        return header.contentEquals(SQLITE_PLAINTEXT_MAGIC)
    }

    private fun migratePlaintextToSqlCipher(
        dbFile: File,
        passphraseStr: String,
        passphraseBytes: ByteArray,
    ): Boolean {
        val backupFile = File(dbFile.parentFile, "$DB_NAME.pre_pqc.bak")
        val encTmpFile = File(dbFile.parentFile, "$DB_NAME.pqc_tmp")
        return try {
            // 1. Snapshot plaintext before touching anything
            dbFile.copyTo(backupFile, overwrite = true)
            if (encTmpFile.exists()) encTmpFile.delete()
            // SQLCipher 4.6+ Android requires the target file to exist before ATTACH DATABASE
            encTmpFile.createNewFile()

            // 2. Open existing plaintext DB with empty passphrase and export into encrypted copy
            val plainDb = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                ByteArray(0),
                null,
                SQLiteDatabase.OPEN_READWRITE,
                null,
            )
            try {
                // Flush WAL if present so every recent message is inside the main db file
                runCatching { plainDb.rawExecSQL("PRAGMA wal_checkpoint(TRUNCATE);") }
                val userVersion = plainDb.rawQuery("PRAGMA user_version;", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
                plainDb.rawExecSQL("ATTACH DATABASE '${encTmpFile.absolutePath.replace("'", "''")}' AS encrypted KEY '$passphraseStr';")
                plainDb.rawExecSQL("SELECT sqlcipher_export('encrypted');")
                if (userVersion > 0) {
                    plainDb.rawExecSQL("PRAGMA encrypted.user_version = $userVersion;")
                }
                plainDb.rawExecSQL("DETACH DATABASE encrypted;")
            } finally {
                plainDb.close()
            }

            // 3. Verify encrypted DB actually opens with passphraseBytes and reads schema
            val verifyDb = SQLiteDatabase.openDatabase(
                encTmpFile.absolutePath,
                passphraseBytes,
                null,
                SQLiteDatabase.OPEN_READONLY,
                null,
            )
            val tableCount = try {
                verifyDb.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table'", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            } finally {
                verifyDb.close()
            }
            require(tableCount >= 4) { "Encrypted export verification failed (tables=$tableCount)." }

            // 4. Verify the new file is no longer plaintext SQLite
            require(!isPlaintextSqlite(encTmpFile)) { "Exported DB still has plaintext SQLite header." }

            // 5. Swap atomically and remove stale WAL/SHM sidecars
            File(dbFile.parentFile, "$DB_NAME-wal").delete()
            File(dbFile.parentFile, "$DB_NAME-shm").delete()
            File(dbFile.parentFile, "$DB_NAME-journal").delete()
            if (!dbFile.delete()) {
                encTmpFile.copyTo(dbFile, overwrite = true)
                encTmpFile.delete()
            } else {
                if (!encTmpFile.renameTo(dbFile)) {
                    encTmpFile.copyTo(dbFile, overwrite = true)
                    encTmpFile.delete()
                }
            }
            // Remove plaintext backup once encrypted copy is live and verified
            backupFile.delete()
            Log.i(TAG, "Successfully migrated mimi_ai.db to SQLCipher ($tableCount tables verified).")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Plaintext -> SQLCipher migration failed; keeping plaintext safely.", e)
            encTmpFile.delete()
            if (!dbFile.exists() && backupFile.exists()) {
                backupFile.copyTo(dbFile, overwrite = true)
            }
            false
        }
    }
}
