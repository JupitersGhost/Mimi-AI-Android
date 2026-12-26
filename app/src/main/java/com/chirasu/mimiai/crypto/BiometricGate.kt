package com.chirasu.mimiai.crypto

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Hardware biometric / device-credential prompt helper backed by an Android Keystore
 * [BiometricPrompt.CryptoObject] when strong biometrics are enrolled.
 *
 * Used for unlocking PQC Vault secrets, viewing identity private keys, rotating keys,
 * and authorizing privileged / destructive Fleet commands.
 */
object BiometricGate {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val CRYPTO_ALIAS = "mimi_biometric_gate_aes256_v1"

    private const val ALLOWED_AUTHENTICATORS =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

    private val lastVerifiedAtMs = AtomicLong(0L)

    fun isAvailable(context: Context): Boolean {
        val status = BiometricManager.from(context).canAuthenticate(ALLOWED_AUTHENTICATORS)
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun isStrongBiometricAvailable(context: Context): Boolean {
        val status = BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }

    /** True if the user recently passed a hardware biometric check within [ttlMs]. */
    fun isRecentlyVerified(ttlMs: Long = 120_000L): Boolean {
        val last = lastVerifiedAtMs.get()
        return last > 0L && (System.currentTimeMillis() - last) <= ttlMs
    }

    /** Clears the short-lived biometric verification session (e.g., on app background/lock). */
    fun clearSession() {
        lastVerifiedAtMs.set(0L)
    }

    /**
     * Authenticates the user before a sensitive or destructive operation.
     *
     * - When [allowBypassIfUnenrolled] is `false` (default for destructive/root operations),
     *   devices without any lockscreen or biometric enrolled fail closed instead of silently succeeding.
     * - When strong biometrics are enrolled and [preferCryptoObject] is true, binds a Keystore
     *   [BiometricPrompt.CryptoObject] so the unlock is cryptographically backed by TEE/StrongBox.
     */
    fun authenticate(
        context: Context,
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit = {},
        allowBypassIfUnenrolled: Boolean = false,
        preferCryptoObject: Boolean = true,
        sessionReuseTtlMs: Long = 0L,
    ) {
        if (sessionReuseTtlMs > 0L && isRecentlyVerified(sessionReuseTtlMs)) {
            onSuccess()
            return
        }
        val activity = context.findFragmentActivity()
        if (activity == null) {
            onError("Biometric host activity unavailable.")
            return
        }
        if (!isAvailable(activity)) {
            if (allowBypassIfUnenrolled) {
                onSuccess()
            } else {
                onError("Set a screen lock or biometric on this device before authorizing privileged Fleet actions.")
            }
            return
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    // Exercise the CryptoObject cipher if bound, confirming Keystore actually unlocked it.
                    val cryptoOk = result.cryptoObject?.cipher?.let { cipher ->
                        runCatching { cipher.doFinal("mimi-auth-ok".toByteArray(Charsets.UTF_8)) }.isSuccess
                    } ?: true
                    if (cryptoOk) {
                        lastVerifiedAtMs.set(System.currentTimeMillis())
                        onSuccess()
                    } else {
                        onError("Hardware keystore verification failed.")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) {
                        onError(errString.toString())
                    }
                }
            },
        )

        // CryptoObject requires BIOMETRIC_STRONG (cannot be combined with DEVICE_CREDENTIAL on API 29,
        // and works alongside negative button on all supported APIs). Fall back cleanly to
        // BIOMETRIC_STRONG | DEVICE_CREDENTIAL if key creation fails or only PIN/pattern is enrolled.
        val cryptoObject = if (preferCryptoObject && isStrongBiometricAvailable(activity)) {
            buildCryptoObject()
        } else {
            null
        }

        if (cryptoObject != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
                .build()
            runCatching { prompt.authenticate(info, cryptoObject) }
                .onFailure {
                    // Fallback without CryptoObject if OEM BiometricPrompt rejects combined authenticators
                    prompt.authenticate(info)
                }
            return
        }

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
            .build()
        prompt.authenticate(info)
    }

    private fun buildCryptoObject(): BiometricPrompt.CryptoObject? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = getOrCreateBiometricKey(recreate = false)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key)
        } catch (_: KeyPermanentlyInvalidatedException) {
            val fresh = getOrCreateBiometricKey(recreate = true)
            cipher.init(Cipher.ENCRYPT_MODE, fresh)
        }
        BiometricPrompt.CryptoObject(cipher)
    }.getOrNull()

    private fun getOrCreateBiometricKey(recreate: Boolean): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (recreate && ks.containsAlias(CRYPTO_ALIAS)) {
            ks.deleteEntry(CRYPTO_ALIAS)
        }
        (ks.getKey(CRYPTO_ALIAS, null) as? SecretKey)?.let { return it }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            CRYPTO_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        }
        gen.init(builder.build())
        return gen.generateKey()
    }

    private tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
        is FragmentActivity -> this
        is ContextWrapper -> baseContext.findFragmentActivity()
        else -> null
    }
}
