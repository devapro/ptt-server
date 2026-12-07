package com.github.devapro.pttdroid.server.routing

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.domain.ChannelRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

@Serializable data class ChannelInfo(val id: Int, val name: String = "", val enabled: Boolean = true, @kotlinx.serialization.SerialName("protected") val requiresPin: Boolean = false)
@Serializable data class ChannelCatalog(val revision: Long, val channels: List<ChannelInfo>)
// null keeps the verifier, empty string removes it, four digits replace it.
@Serializable data class ChannelEdit(val id: Int, val name: String, val enabled: Boolean, val pin: String? = null)
@Serializable data class ChannelUpdate(val revision: Long, val channels: List<ChannelEdit>)
@Serializable private data class StoredChannel(val id: Int, val name: String = "", val enabled: Boolean = true, val verifier: String = "")
@Serializable private data class StoredDirectory(val revision: Long = 0, val channels: List<StoredChannel> = emptyList())

internal fun secretEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/** One lock serializes validation + admission with edits + immediate revocation. */
internal class ChannelDirectory(private val config: ServerConfig, private val registry: ChannelRegistry) {
    private val lock = Mutex()
    private val json = Json { encodeDefaults = true }
    private val path = config.channelFile.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath() }
    private var data = if (path != null && Files.exists(path)) json.decodeFromString<StoredDirectory>(Files.readString(path)) else StoredDirectory()
    private val failures = mutableMapOf<Int, Pair<Int, Long>>()
    private val random = SecureRandom()

    init {
        require(data.channels.map { it.id }.distinct().size == data.channels.size)
        require(data.channels.all { it.id in config.channelRange && it.name.length <= 64 && (it.verifier.isEmpty() || it.verifier.matches(Regex("[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+"))) })
        require(config.adminPassword.isEmpty() || (config.requiresAuth && config.adminPassword.length == 6 && config.adminPassword.all { it in '0'..'9' } && config.adminPassword != config.accessToken && config.channelFile.isNotBlank())) {
            "Channel administration requires a relay token, a separate six-digit administrative PIN and a persistent channel file"
        }
    }

    private fun entry(id: Int) = data.channels.firstOrNull { it.id == id } ?: StoredChannel(id)
    private fun catalogLocked() = ChannelCatalog(data.revision, config.channelRange.map { id ->
        entry(id).let { ChannelInfo(id, it.name, it.enabled, it.verifier.isNotEmpty()) }
    })
    suspend fun catalog() = lock.withLock { catalogLocked() }
    private fun validPin(pin: String) = pin.length == 4 && pin.all { it in '0'..'9' }
    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
    private fun verifier(pin: String): String {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(derive(pin, salt))
    }
    private fun matches(pin: String, stored: String): Boolean {
        if (!validPin(pin)) return false
        val (salt, expected) = stored.split(":", limit = 2)
        return MessageDigest.isEqual(derive(pin, Base64.getDecoder().decode(salt)), Base64.getDecoder().decode(expected))
    }
    // Bounded per-channel and administrative failure buckets, independent of spoofable IP headers.
    // An attacker holding the shared relay token can temporarily lock a channel; no unbounded map.
    private fun blocked(key: Int, now: Long): Boolean {
        val prior = failures[key] ?: return false
        if (now - prior.second >= 60_000) { failures.remove(key); return false }
        return prior.first >= 5
    }
    private fun fail(key: Int, now: Long) {
        val prior = failures[key]
        failures[key] = if (prior == null || now - prior.second >= 60_000) 1 to now else (prior.first + 1) to prior.second
    }
    suspend fun adminAllowed(password: String): Boolean = lock.withLock {
        val now = System.currentTimeMillis()
        if (config.adminPassword.isEmpty() || blocked(0, now)) return@withLock false
        if (!secretEquals(password, config.adminPassword)) { fail(0, now); return@withLock false }
        failures.remove(0)
        true
    }

    /** Returns the protocol rejection, or null after the supplied join executes under lock. */
    suspend fun admit(id: Int, pin: String?, join: suspend () -> Unit): String? = lock.withLock {
        val row = entry(id)
        if (!row.enabled) return@withLock "channel_disabled"
        if (row.verifier.isNotEmpty()) {
            // Missing PIN is a prompt, not a guessing attempt.
            if (pin.isNullOrEmpty()) return@withLock "channel_pin_required"
            val now = System.currentTimeMillis()
            if (blocked(id, now)) return@withLock "channel_pin_rate_limited"
            if (!matches(pin, row.verifier)) { fail(id, now); return@withLock "channel_pin_invalid" }
            failures.remove(id)
        }
        join()
        null
    }

    suspend fun update(change: ChannelUpdate): ChannelCatalog? = lock.withLock {
        if (change.revision != data.revision) return@withLock null
        require(change.channels.size <= config.maxChannel)
        require(change.channels.map { it.id }.distinct().size == change.channels.size)
        require(change.channels.all { it.id in config.channelRange && it.name.length <= 64 && (it.pin == null || it.pin.isEmpty() || validPin(it.pin)) })
        val target = requireNotNull(path)
        val rows = data.channels.associateBy { it.id }.toMutableMap()
        val revoke = mutableListOf<Int>()
        for (edit in change.channels) {
            val old = entry(edit.id)
            val hash = when {
                edit.pin == null -> old.verifier
                edit.pin.isEmpty() -> ""
                old.verifier.isNotEmpty() && matches(edit.pin, old.verifier) -> old.verifier
                else -> verifier(edit.pin)
            }
            if (old.enabled != edit.enabled || old.verifier != hash) revoke += edit.id
            rows[edit.id] = StoredChannel(edit.id, edit.name.trim(), edit.enabled, hash)
        }
        val next = StoredDirectory(data.revision + 1, rows.values.sortedBy { it.id })
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, ".channels-", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(StoredDirectory.serializer(), next))
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
        data = next
        // Do not admit a new connection before every old membership has been removed.
        withContext(NonCancellable) {
            for (id in revoke) { registry.revokeChannel(id); failures.remove(id) }
        }
        catalogLocked()
    }
}
