package com.chirasu.mimiai.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Mimi's `/deploy-keys <password>` chat command.
 *
 * The password must never be persisted in chat history: history is replayed to the LLM on
 * later turns (possibly a remote node or cloud model), and also feeds the chat title, the
 * web-search planner and auto-memory. So the message is stored redacted and the password is
 * handed to the generation service in memory only, keyed by the user message id.
 */
object FleetDeployCommand {

    data class Parsed(val password: String, val force: Boolean, val redacted: String)

    private val PREFIXES = listOf(
        "/deploy-keys", "/deploy-key", "/ssh-deploy", "/ssh-copy-id", "/pwless",
        "deploy ssh keys", "deploy ssh key", "deploy keys", "deploy key",
        "setup pwless", "setup pw-less", "setup passwordless",
        "enable passwordless", "enable pwless", "enable pw-less",
    ).sortedByDescending { it.length } // longest first so "deploy ssh keys" beats "deploy key"

    private val FILLER = setOf(
        "key", "keys", "ssh", "deploy", "setup", "pwless", "passwordless", "pw-less",
        "fleet", "all", "to", "the", "force", "--force", "-f",
    )
    private val FORCE = setOf("force", "--force", "-f")

    private val vault = ConcurrentHashMap<Long, String>()

    /** Returns null when [text] isn't a deploy command. [Parsed.password] may be blank. */
    fun parse(text: String): Parsed? {
        val trimmed = text.trim()
        val prefix = PREFIXES.firstOrNull { trimmed.lowercase().startsWith(it) } ?: return null
        val args = trimmed.drop(prefix.length).trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val force = args.any { it.lowercase() in FORCE }
        val password = args.lastOrNull { it.lowercase() !in FILLER }.orEmpty()
        val redacted = buildString {
            append(trimmed.take(prefix.length))
            if (force) append(" force")
            if (password.isNotEmpty()) append(" ••••••••")
        }
        return Parsed(password, force, redacted)
    }

    fun stash(userMessageId: Long, password: String) {
        if (password.isNotEmpty()) vault[userMessageId] = password
    }

    /** One-shot: the password is removed from memory as soon as it's read. */
    fun take(userMessageId: Long): String? = vault.remove(userMessageId)
}
