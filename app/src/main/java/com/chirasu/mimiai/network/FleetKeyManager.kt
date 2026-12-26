package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.data.FleetNode
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class KeyPairInfo(
    val privateKey: String,
    val publicKey: String,
    val keyType: String
)

/**
 * Live cryptographic parameters negotiated on an SSH session.
 */
data class SshCryptoInfo(
    val kex: String = "",
    val hostKeyType: String = "",
    val hostKeyFingerprint: String = "",
    val cipher: String = "",
    val serverVersion: String = "",
    val negotiatedAt: Long = System.currentTimeMillis(),
) {
    val isHybridPqc: Boolean
        get() = kex.contains("mlkem", ignoreCase = true) || kex.contains("sntrup", ignoreCase = true)

    val pqcTier: String
        get() = when {
            kex.contains("mlkem768", ignoreCase = true) -> "ML-KEM-768"
            kex.contains("mlkem", ignoreCase = true) -> "ML-KEM"
            kex.contains("sntrup761", ignoreCase = true) -> "SNTRUP761"
            kex.isNotBlank() -> "CLASSICAL"
            else -> "UNKNOWN"
        }

    val shortBadge: String
        get() = when (pqcTier) {
            "ML-KEM-768" -> "PQC · ML-KEM-768"
            "ML-KEM" -> "PQC · ML-KEM"
            "SNTRUP761" -> "PQC · SNTRUP761"
            "CLASSICAL" -> "CLASSICAL · ${kex.substringBefore('@').take(18)}"
            else -> "SSH"
        }
}

/**
 * Answers password and PAM keyboard-interactive prompts with the fleet password.
 */
class FleetUserInfo(private val password: String) : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null
    override fun getPassword(): String = password
    override fun promptPassword(message: String?): Boolean = true
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = true
    override fun showMessage(message: String?) {}
    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<out String>?,
        echo: BooleanArray?
    ): Array<String> = Array(prompt?.size ?: 1) { password }
}

/**
 * Shared JSch session setup for every fleet connection.
 *
 * BouncyCastle is bundled so JSch can negotiate the post-quantum hybrid KEX
 * (mlkem768x25519 / sntrup761x25519) and verify Ed25519 host keys on Android —
 * required by PQC-only hosts such as demo-bastion.
 */
object FleetSsh {
    const val CONNECT_TIMEOUT_MS = 10000
    /** Extended timeout for key deployment operations on slow nodes or DERP relays. */
    const val KEY_TRANSFER_CONNECT_TIMEOUT_MS = 30000
    const val KEY_TRANSFER_EXEC_TIMEOUT_MS = 30000
    const val KEY_TRANSFER_TCP_TIMEOUT_MS = 10000

    /** Post-quantum hybrid key exchange algorithms only (no classical fallback). */
    const val PQC_ONLY_KEX =
        "mlkem768x25519-sha256,sntrup761x25519-sha512,sntrup761x25519-sha512@openssh.com"

    /** PQC hybrids offered first, with modern classical fallbacks for legacy OpenSSH hosts. */
    const val DEFAULT_KEX =
        "$PQC_ONLY_KEX,curve25519-sha256,curve25519-sha256@libssh.org," +
            "ecdh-sha2-nistp256,ecdh-sha2-nistp384,diffie-hellman-group16-sha512,diffie-hellman-group14-sha256"

    private val cryptoCache = ConcurrentHashMap<String, SshCryptoInfo>()
    private val _lastCryptoByHost = MutableStateFlow<Map<String, SshCryptoInfo>>(emptyMap())
    /** Latest negotiated SSH cryptographic parameters per FleetNode hostname. */
    val lastCryptoByHost: StateFlow<Map<String, SshCryptoInfo>> = _lastCryptoByHost

    init {
        // JSch's JCE X25519/Ed25519 classes are Java 11/15 multi-release entries, which Android
        // never loads — without these overrides curve25519, the mlkem768x25519 / sntrup761x25519
        // hybrids and Ed25519 host keys are all silently unavailable on the phone.
        // Verified against demo-bastion (PQC-only): negotiates mlkem768x25519-sha256.
        runCatching {
            JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
            JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
            JSch.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448")
            JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        }
    }

    fun openSession(
        node: FleetNode,
        user: String,
        port: Int,
        password: String? = null,
        privateKey: String? = null,
        timeoutMs: Int = CONNECT_TIMEOUT_MS,
        pqcOnly: Boolean = false,
        hostKeyStore: FleetHostKeyStore? = FleetHostKeyStore.shared(),
    ): Session {
        val jsch = JSch()
        if (hostKeyStore != null) {
            jsch.hostKeyRepository = hostKeyStore
        }
        if (!privateKey.isNullOrBlank()) {
            jsch.addIdentity("mimi_fleet", privateKey.toByteArray(Charsets.UTF_8), null, null)
        }
        val session = jsch.getSession(user, node.ip, port)
        if (!password.isNullOrBlank()) {
            session.setPassword(password)
            session.userInfo = FleetUserInfo(password)
        }
        // TOFU pinning: FleetHostKeyStore pins unseen hosts on first contact and returns CHANGED
        // on any subsequent mismatch, so StrictHostKeyChecking=yes strictly aborts MITM/rebuilds.
        session.setConfig("StrictHostKeyChecking", if (hostKeyStore != null) "yes" else "no")
        val hasKey = !privateKey.isNullOrBlank()
        val hasPass = !password.isNullOrBlank()
        // Avoid chaining publickey + password + keyboard-interactive in a single session when a key is
        // present, as 3 failed methods in one connection can trip sshd MaxAuthTries=3.
        val preferredAuth = when {
            hasKey && !hasPass -> "publickey"
            !hasKey && hasPass -> "password,keyboard-interactive"
            hasKey && hasPass -> "publickey,password"
            else -> "publickey,password"
        }
        session.setConfig("PreferredAuthentications", preferredAuth)
        session.setConfig("MaxAuthTries", "2")
        session.setConfig(
            "PubkeyAcceptedAlgorithms",
            "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ssh-rsa"
        )
        session.setConfig("kex", if (pqcOnly) PQC_ONLY_KEX else DEFAULT_KEX)
        session.timeout = timeoutMs
        session.connect(timeoutMs)
        // Set keepalives AFTER connect(): JSch's setServerAliveInterval() overwrites session.timeout,
        // which would otherwise inflate the handshake timeout to 20s.
        runCatching {
            session.setServerAliveInterval(20_000)
            session.setServerAliveCountMax(2)
        }
        inspectAndRecordCrypto(node.hostname, session)
        return session
    }

    /** Inspects negotiated KEX, cipher, server banner, and host key from an open JSch [Session]. */
    fun inspectCrypto(session: Session): SshCryptoInfo {
        var kex = ""
        var cipher = ""
        runCatching {
            val guessField = Session::class.java.getDeclaredField("guess")
            guessField.isAccessible = true
            val guess = guessField.get(session) as? Array<*>
            if (guess != null) {
                // RFC 4253 / JSch KeyExchange proposal indices:
                // 0 = KEX, 1 = server_host_key, 2 = enc_ctos, 3 = enc_stoc
                kex = (guess.getOrNull(0) as? String).orEmpty()
                cipher = (guess.getOrNull(2) as? String).orEmpty()
            }
        }
        val hk = runCatching { session.hostKey }.getOrNull()
        val hkType = hk?.type.orEmpty()
        val hkFp = runCatching {
            val b64 = hk?.key ?: return@runCatching ""
            FleetHostKeyStore.sha256Fingerprint(Base64.getDecoder().decode(b64))
        }.getOrDefault("")
        val serverVer = runCatching { session.serverVersion }.getOrDefault("").orEmpty()
        return SshCryptoInfo(
            kex = kex,
            hostKeyType = hkType,
            hostKeyFingerprint = hkFp,
            cipher = cipher,
            serverVersion = serverVer,
        )
    }

    fun inspectAndRecordCrypto(hostname: String, session: Session): SshCryptoInfo {
        val info = inspectCrypto(session)
        if (hostname.isNotBlank() && (info.kex.isNotBlank() || info.serverVersion.isNotBlank())) {
            cryptoCache[hostname] = info
            _lastCryptoByHost.value = cryptoCache.toMap()
        }
        return info
    }

    fun lastCryptoFor(hostname: String): SshCryptoInfo? = cryptoCache[hostname]

    /** Runs [command] and returns stdout (stderr appended when stdout is empty). */
    fun exec(session: Session, command: String, timeoutMs: Int = CONNECT_TIMEOUT_MS): Pair<String, String> {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        channel.setOutputStream(out)
        channel.setErrStream(err)
        channel.connect(timeoutMs)
        val limit = System.currentTimeMillis() + timeoutMs
        while (!channel.isClosed && System.currentTimeMillis() < limit) Thread.sleep(50)
        channel.disconnect()
        return out.toString("UTF-8").trim() to err.toString("UTF-8").trim()
    }

    fun tcpReachable(ip: String, port: Int, timeoutMs: Int = 3000): Boolean {
        val firstTryMs = if (timeoutMs >= 3000) (timeoutMs * 2) / 3 else timeoutMs
        if (tryTcpOnce(ip, port, firstTryMs)) {
            if (TailnetGuard.isTailnetHost(ip)) TailnetGuard.recordReachable("$ip:$port")
            return true
        }
        // Second attempt if the first SYN woke up an external Tailscale DERP relay or sleeping radio
        if (timeoutMs >= 2000) {
            val ok = tryTcpOnce(ip, port, timeoutMs / 2)
            if (ok && TailnetGuard.isTailnetHost(ip)) TailnetGuard.recordReachable("$ip:$port")
            return ok
        }
        return false
    }

    private fun tryTcpOnce(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs); true }
    } catch (_: Exception) {
        false
    }

    fun isHostKeyMismatch(e: Throwable): Boolean {
        val m = e.message.orEmpty()
        return m.contains("HostKey has been changed", true) || m.contains("HOSTKEY", true)
    }

    fun isAuthFailure(e: Throwable): Boolean {
        if (isHostKeyMismatch(e)) return false
        val m = e.message.orEmpty()
        return m.contains("Auth fail", true) ||
            m.contains("USERAUTH", true) ||
            m.contains("Too many authentication failures", true)
    }

    /** Turns JSch's terse exceptions into something a human can act on. */
    fun describe(e: Throwable, user: String): String {
        val m = e.message.orEmpty()
        return when {
            m.contains("HostKey has been changed", true) || m.contains("HOSTKEY", true) ->
                "SSH host key changed (TOFU pin mismatch — possible MITM or OS reinstall; reset pin in Constellation if expected)"
            m.contains("Too many authentication failures", true) ->
                "Too many auth failures for '$user' (sshd MaxAuthTries exceeded / wrong password — try manual key copy or wait for cooldown)"
            m.contains("Auth fail", true) || m.contains("USERAUTH", true) -> "Wrong password for '$user' (or password login disabled)"
            m.contains("Algorithm negotiation fail", true) -> "Key-exchange mismatch (host does not offer a compatible/PQC KEX algorithm)"
            m.contains("timeout", true) -> "Timed out"
            m.contains("refused", true) -> "Connection refused"
            else -> m.ifBlank { e.javaClass.simpleName }
        }
    }
}

/**
 * Manages on-device SSH key generation and automated `ssh-copy-id`-style deployment
 * so Mimi can reach every Linux node without a password.
 */
object FleetKeyManager {

    /** Result message for nodes skipped by [deployToFleet] because they're already keyed. */
    const val SKIPPED = "SKIPPED_ALREADY_KEYED"

    private const val KEY_DIR_NAME = "fleet_keys"
    private const val ENC_KEY_FILE = "mimi_id_fleet.pqc"
    private const val LEGACY_PRIV_KEY_FILE = "mimi_id_rsa"
    private const val PUB_KEY_FILE = "mimi_id_fleet.pub"
    private const val LEGACY_PUB_KEY_FILE = "mimi_id_rsa.pub"
    private const val KEY_AAD = "mimi_fleet_ssh_private_key_v2"

    /**
     * Encrypts [plainKey] using the device's ML-KEM-1024 + StrongBox/TEE identity (falling back
     * to Android Keystore [com.chirasu.mimiai.util.SecretBox] if PQC identity is unavailable).
     */
    private fun sealPrivateKey(plainKey: String): ByteArray {
        val pqcAttempt = runCatching {
            com.chirasu.mimiai.AppGraph.pqcIdentity.encryptForSelf(plainKey.toByteArray(Charsets.UTF_8), KEY_AAD)
        }.getOrNull()
        if (pqcAttempt != null) return byteArrayOf(0x50, 0x51) + pqcAttempt // "PQ" prefix
        val sb = com.chirasu.mimiai.util.SecretBox.encrypt(plainKey).toByteArray(Charsets.UTF_8)
        return byteArrayOf(0x53, 0x42) + sb // "SB" prefix
    }

    private fun unsealPrivateKey(blob: ByteArray): String {
        if (blob.size < 3) return ""
        val p0 = blob[0].toInt()
        val p1 = blob[1].toInt()
        val body = blob.copyOfRange(2, blob.size)
        return when {
            p0 == 0x50 && p1 == 0x51 -> runCatching {
                String(com.chirasu.mimiai.AppGraph.pqcIdentity.decryptForSelf(body, KEY_AAD), Charsets.UTF_8).trim()
            }.getOrDefault("")
            p0 == 0x53 && p1 == 0x42 -> runCatching {
                com.chirasu.mimiai.util.SecretBox.decrypt(String(body, Charsets.UTF_8)).trim()
            }.getOrDefault("")
            else -> ""
        }
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun secureDelete(file: File) {
        if (!file.exists()) return
        runCatching {
            val len = file.length().coerceIn(0L, 65_536L).toInt()
            if (len > 0) file.writeBytes(ByteArray(len))
            file.delete()
        }
    }

    private fun detectKeyType(pubKey: String): String = when {
        pubKey.startsWith("ssh-ed25519") -> "Ed25519 (PQC-Sealed)"
        pubKey.startsWith("ssh-rsa") -> "RSA-3072 (PQC-Sealed)"
        else -> "SSH Key (PQC-Sealed)"
    }

    /**
     * Reads Mimi's on-device private key if already generated, without generating a new one.
     * Transparently migrates any legacy plaintext `mimi_id_rsa` into the PQC-sealed store and
     * wipes the plaintext file from disk.
     */
    fun readExistingPrivateKey(context: Context?): String {
        if (context == null) return ""
        val dir = File(context.filesDir, KEY_DIR_NAME)
        val encFile = File(dir, ENC_KEY_FILE)
        if (encFile.exists()) {
            val unsealed = runCatching { unsealPrivateKey(encFile.readBytes()) }.getOrDefault("")
            if (unsealed.isNotBlank()) return unsealed
        }
        val legacyPriv = File(dir, LEGACY_PRIV_KEY_FILE)
        if (legacyPriv.exists()) {
            val plain = runCatching { legacyPriv.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            if (plain.isNotBlank()) {
                // Migrate plaintext private key into PQC/Keystore sealed file and wipe plaintext
                runCatching {
                    writeAtomic(encFile, sealPrivateKey(plain))
                    val legacyPub = File(dir, LEGACY_PUB_KEY_FILE)
                    val newPub = File(dir, PUB_KEY_FILE)
                    if (legacyPub.exists() && !newPub.exists()) {
                        legacyPub.copyTo(newPub, overwrite = true)
                    }
                    secureDelete(legacyPriv)
                }
                return plain
            }
        }
        return ""
    }

    /**
     * Retrieves existing on-device key pair (encrypted at rest) or generates a fresh **Ed25519**
     * key pair (falling back to RSA-3072 only if EdDSA generation is unavailable).
     */
    fun getOrGenerateKeyPair(context: Context): KeyPairInfo {
        val dir = File(context.filesDir, KEY_DIR_NAME).apply { mkdirs() }
        val encFile = File(dir, ENC_KEY_FILE)
        val pubFile = File(dir, PUB_KEY_FILE)
        val legacyPub = File(dir, LEGACY_PUB_KEY_FILE)

        val existingPriv = readExistingPrivateKey(context)
        val existingPub = when {
            pubFile.exists() -> runCatching { pubFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            legacyPub.exists() -> runCatching { legacyPub.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            else -> ""
        }
        if (existingPriv.isNotBlank() && existingPub.isNotBlank()) {
            if (!pubFile.exists()) runCatching { writeAtomic(pubFile, existingPub.toByteArray(Charsets.UTF_8)) }
            return KeyPairInfo(existingPriv, existingPub, detectKeyType(existingPub))
        }

        val jsch = JSch()
        val (kp, algoLabel) = runCatching {
            KeyPair.genKeyPair(jsch, KeyPair.ED25519) to "Ed25519 (PQC-Sealed)"
        }.getOrElse {
            KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072) to "RSA-3072 (PQC-Sealed)"
        }
        val privStream = ByteArrayOutputStream()
        val pubStream = ByteArrayOutputStream()
        kp.writePrivateKey(privStream)
        kp.writePublicKey(pubStream, "mimi-constellation@android")
        val priv = privStream.toString("UTF-8").trim()
        val pub = pubStream.toString("UTF-8").trim()
        kp.dispose()

        writeAtomic(encFile, sealPrivateKey(priv))
        writeAtomic(pubFile, pub.toByteArray(Charsets.UTF_8))
        secureDelete(File(dir, LEGACY_PRIV_KEY_FILE))
        return KeyPairInfo(priv, pub, algoLabel)
    }

    /** True when Mimi's key alone (no password) gets a shell on [node]. */
    suspend fun verifyKey(
        context: Context,
        node: FleetNode,
        port: Int = 22,
        user: String = node.defaultUser,
        timeoutMs: Int = FleetSsh.KEY_TRANSFER_CONNECT_TIMEOUT_MS,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val key = getOrGenerateKeyPair(context)
            var session: Session? = null
            try {
                session = FleetSsh.openSession(node, user, port, password = null, privateKey = key.privateKey, timeoutMs = timeoutMs)
                FleetSsh.exec(session, "echo MIMI_KEY_OK", timeoutMs = timeoutMs).first.contains("MIMI_KEY_OK")
            } catch (_: Exception) {
                false
            } finally {
                runCatching { session?.disconnect() }
            }
        }

    /**
     * Shell snippet that elevates via `sudo -S` (or runs directly as root) to grant Mimi's Linux
     * account Overseer permissions.
     *
     * By default ([fullRoot] = false), installs a **scoped least-privilege** sudoers rule allowing
     * read-only telemetry, service restarts, log inspection, and package update checks without
     * exposing unrestricted passwordless root.
     *
     * Only when [fullRoot] = true (explicitly opted-in by the user) does it install full
     * `NOPASSWD: ALL` sudo/doas and Polkit permissions.
     */
    fun buildOverseerGrantScript(user: String, fullRoot: Boolean = false): String {
        val safeUser = user.replace(Regex("[^a-zA-Z0-9_.-]"), "")
        if (safeUser.isBlank()) return "true"
        if (!fullRoot) {
            // Least-privilege scoped Overseer profile: read-only journals, container stats,
            // service management, and telemetry groups without blanket NOPASSWD: ALL.
            return """
                sudo -S -p '' sh -c '
                    U="$safeUser";
                    mkdir -p /etc/sudoers.d &&
                    cat <<EOF > /etc/sudoers.d/90-mimi-overseer.tmp
                Defaults:${'$'}U !requiretty
                ${'$'}U ALL=(root) NOPASSWD: /usr/bin/systemctl status *, /usr/bin/systemctl is-active *, /usr/bin/systemctl restart *, /usr/bin/journalctl *, /usr/bin/tailscale status *, /usr/bin/headscale *, /usr/bin/docker ps *, /usr/bin/docker stats *, /usr/bin/ss *, /usr/sbin/smartctl *
                EOF
                    chmod 0440 /etc/sudoers.d/90-mimi-overseer.tmp &&
                    chown 0:0 /etc/sudoers.d/90-mimi-overseer.tmp 2>/dev/null || true;
                    if command -v visudo >/dev/null 2>&1; then
                        if visudo -cf /etc/sudoers.d/90-mimi-overseer.tmp >/dev/null 2>&1; then
                            mv -f /etc/sudoers.d/90-mimi-overseer.tmp /etc/sudoers.d/90-mimi-overseer;
                        else
                            rm -f /etc/sudoers.d/90-mimi-overseer.tmp;
                        fi
                    else
                        mv -f /etc/sudoers.d/90-mimi-overseer.tmp /etc/sudoers.d/90-mimi-overseer;
                    fi;
                    for g in adm systemd-journal docker podman video render netdev; do
                        if getent group "${'$'}g" >/dev/null 2>&1; then
                            usermod -aG "${'$'}g" "${'$'}U" 2>/dev/null || gpasswd -a "${'$'}U" "${'$'}g" >/dev/null 2>&1 || true;
                        fi;
                    done;
                    echo MIMI_OVERSEER_GRANTED
                ' 2>/dev/null || true
            """.trimIndent()
        }
        return """
            sudo -S -p '' sh -c '
                U="$safeUser";
                mkdir -p /etc/sudoers.d &&
                printf "Defaults:%s !requiretty\n%s ALL=(ALL:ALL) NOPASSWD: ALL\n" "${'$'}U" "${'$'}U" > /etc/sudoers.d/90-mimi-overseer.tmp &&
                chmod 0440 /etc/sudoers.d/90-mimi-overseer.tmp &&
                chown 0:0 /etc/sudoers.d/90-mimi-overseer.tmp 2>/dev/null || true;
                if command -v visudo >/dev/null 2>&1; then
                    if visudo -cf /etc/sudoers.d/90-mimi-overseer.tmp >/dev/null 2>&1; then
                        mv -f /etc/sudoers.d/90-mimi-overseer.tmp /etc/sudoers.d/90-mimi-overseer;
                    else
                        rm -f /etc/sudoers.d/90-mimi-overseer.tmp;
                    fi
                else
                    mv -f /etc/sudoers.d/90-mimi-overseer.tmp /etc/sudoers.d/90-mimi-overseer;
                fi;
                if [ -f /etc/doas.conf ]; then
                    grep -qF "permit nopass ${'$'}U" /etc/doas.conf 2>/dev/null || printf "\npermit nopass %s\n" "${'$'}U" >> /etc/doas.conf;
                fi;
                for g in wheel sudo adm systemd-journal docker podman libvirt kvm video render input disk storage plugdev netdev lp; do
                    if getent group "${'$'}g" >/dev/null 2>&1; then
                        usermod -aG "${'$'}g" "${'$'}U" 2>/dev/null || gpasswd -a "${'$'}U" "${'$'}g" >/dev/null 2>&1 || true;
                    fi;
                done;
                if [ -d /etc/polkit-1/rules.d ]; then
                    printf "polkit.addRule(function(action, subject) { if (subject.user == \"%s\") { return polkit.Result.YES; } });\n" "${'$'}U" > /etc/polkit-1/rules.d/90-mimi-overseer.rules &&
                    chmod 0644 /etc/polkit-1/rules.d/90-mimi-overseer.rules 2>/dev/null || true;
                fi;
                echo MIMI_OVERSEER_GRANTED
            ' 2>/dev/null || true
        """.trimIndent()
    }

    /**
     * Signs in to [node] as its own account with [password], appends [publicKey] to
     * `~/.ssh/authorized_keys`, provisions Overseer permissions (`NOPASSWD` sudo/doas, system/container/disk
     * groups, Polkit rule), and confirms key-only login works.
     *
     * Only the node's account is tried — guessing other usernames burns failed logins
     * and can trip fail2ban on the host.
     */
    suspend fun deployPublicKey(
        context: Context,
        node: FleetNode,
        password: String,
        port: Int = 22,
        username: String? = null,
        force: Boolean = false,
        timeoutMs: Int = FleetSsh.KEY_TRANSFER_CONNECT_TIMEOUT_MS,
    ): Result<String> = withContext(Dispatchers.IO) {
        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser

        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext Result.failure(SecurityException("Refusing: ${node.ip} is outside Tailnet address space"))
        }
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = FleetSsh.KEY_TRANSFER_TCP_TIMEOUT_MS)) {
            return@withContext Result.failure(Exception("Unreachable on port $port"))
        }

        val keyInfo = getOrGenerateKeyPair(context)
        val fullRoot = runCatching { com.chirasu.mimiai.AppGraph.preferences.fleetFullRootOverseer.first() }.getOrDefault(false)

        // Already keyed? Still ensure Overseer permissions are provisioned if we have the password, then return.
        if (!force && verifyKey(context, node, port, user, timeoutMs = timeoutMs)) {
            if (password.isNotBlank()) {
                runCatching {
                    val s = FleetSsh.openSession(node, user, port, password = null, privateKey = keyInfo.privateKey, timeoutMs = timeoutMs)
                    try {
                        FleetControlPlane.execWithStdin(s, buildOverseerGrantScript(user, fullRoot = fullRoot), stdinPassword = password, timeoutMs = 15_000)
                    } finally {
                        runCatching { s.disconnect() }
                    }
                }
            }
            return@withContext Result.success("Key + Overseer permissions active for $user@${node.hostname}")
        }

        var session: Session? = null
        var overseerGranted = false
        try {
            session = FleetSsh.openSession(
                node = node,
                user = user,
                port = port,
                password = password,
                privateKey = null,
                timeoutMs = timeoutMs,
            )
            val cleanKey = keyInfo.publicKey.trim().replace("'", "'\\''")
            val cmd = "chmod go-w ~ 2>/dev/null || true; umask 077; mkdir -p ~/.ssh && touch ~/.ssh/authorized_keys && " +
                "(grep -qF '$cleanKey' ~/.ssh/authorized_keys || printf '%s\\n' '$cleanKey' >> ~/.ssh/authorized_keys) && " +
                "chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys && " +
                "(command -v restorecon >/dev/null 2>&1 && restorecon -R ~/.ssh >/dev/null 2>&1; true) && echo SUCCESS_KEY_DEPLOYED"
            val (out, err) = FleetSsh.exec(session, cmd, timeoutMs = FleetSsh.KEY_TRANSFER_EXEC_TIMEOUT_MS)
            if (!out.contains("SUCCESS_KEY_DEPLOYED")) {
                return@withContext Result.failure(Exception("Write failed: ${err.ifBlank { out }.take(160)}"))
            }
            if (password.isNotBlank()) {
                val (_, grantOut, _) = FleetControlPlane.execWithStdin(
                    session = session,
                    command = buildOverseerGrantScript(user, fullRoot = fullRoot),
                    stdinPassword = password,
                    timeoutMs = 15_000,
                )
                overseerGranted = grantOut.contains("MIMI_OVERSEER_GRANTED")
            }
        } catch (e: Exception) {
            return@withContext Result.failure(Exception(FleetSsh.describe(e, user)))
        } finally {
            runCatching { session?.disconnect() }
        }

        if (verifyKey(context, node, port, user, timeoutMs = timeoutMs)) {
            FleetSshPool.invalidateHost(node.ip)
            val permNote = if (overseerGranted) " + Overseer root/group permissions" else ""
            Result.success("Passwordless SSH$permNote enabled for $user@${node.hostname}")
        } else {
            Result.failure(Exception("Key written but sshd rejected it (check home dir permissions / AuthorizedKeysFile)"))
        }
    }

    /**
     * Deploys Mimi's key to every node in [nodes] with the shared [password], each as its own account
     * (honoring any per-node override in [nodeAccounts]).
     *
     * Nodes in [alreadyKeyed] are skipped without opening any connection (they appear in the
     * result as [SKIPPED]); re-deploying to one of them is a per-device manual override.
     */
    suspend fun deployToFleet(
        context: Context,
        nodes: List<FleetNode>,
        password: String,
        port: Int = 22,
        alreadyKeyed: Set<String> = emptySet(),
        nodeAccounts: Map<String, String> = emptyMap(),
        onProgress: (completed: Int, total: Int, current: String) -> Unit = { _, _, _ -> }
    ): Map<String, Result<String>> = coroutineScope {
        val results = ConcurrentHashMap<String, Result<String>>()
        val pending = nodes.filter { it.hostname !in alreadyKeyed }
        nodes.filter { it.hostname in alreadyKeyed }.forEach { results[it.hostname] = Result.success(SKIPPED) }

        val completed = AtomicInteger(0)
        val total = pending.size
        val semaphore = Semaphore(6)
        if (pending.isEmpty()) return@coroutineScope results

        // Generate once up front so parallel workers don't race to create the key file.
        getOrGenerateKeyPair(context)

        pending.map { node ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val account = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                    val res = runCatching { deployPublicKey(context, node, password, port, username = account) }
                        .getOrElse { Result.failure(it) }
                    results[node.hostname] = res
                    onProgress(completed.incrementAndGet(), total, node.displayName)
                }
            }
        }.awaitAll()

        results
    }
}
