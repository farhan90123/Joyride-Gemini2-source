package inc.`fun`.joyride.gemini

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.Key
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class KeyValidationStatus {
    UNKNOWN, VALIDATING, VALID, INVALID, QUOTA_LIMITED, NETWORK_ERROR, UNSUPPORTED_MODEL
}

enum class KeyConnectionStatus {
    IDLE, ACTIVE, BACKOFF, ERROR, DISABLED
}

/**
 * Represents a single dynamically registered Gemini API key and its live stats.
 * The raw secret is stored separately via encrypted storage and never exposed by toString().
 */
data class ApiKeyEntry(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val maskedKey: String,
    val enabled: Boolean = true,
    val projectGroup: String = "",
    val validationStatus: KeyValidationStatus = KeyValidationStatus.UNKNOWN,
    val connectionStatus: KeyConnectionStatus = KeyConnectionStatus.IDLE,
    val lastError: String? = null,
    val compatibleModels: Set<String> = emptySet(),
    val totalRequests: Long = 0,
    val successfulRequests: Long = 0,
    val failedRequests: Long = 0,
    val rateLimitHits: Long = 0,
    val activeRequests: Int = 0,
    val avgLatencyMs: Double = 0.0,
    val lastUsedAtMs: Long = 0,
    val backoffUntilMs: Long = 0,
    val lastValidatedAtMs: Long = 0
)

/** Abstraction allowing JVM unit tests without AndroidKeyStore. */
interface KeyStorageBackend {
    fun load(): List<StoredKeyRecord>
    fun save(records: List<StoredKeyRecord>)
}

data class StoredKeyRecord(
    val entry: ApiKeyEntry,
    val secret: String
)

/**
 * AndroidKeyStore AES-256-GCM encrypted store for an unlimited number of Gemini API keys.
 */
class AndroidEncryptedKeyStorage(context: Context) : KeyStorageBackend {
    private val prefs = context.getSharedPreferences("gemini_keys_secure", Context.MODE_PRIVATE)
    private val alias = "joyride.gemini.keys.v1"

    private fun getOrCreateKey(): Key {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }

    override fun load(): List<StoredKeyRecord> {
        val encoded = prefs.getString("payload", null) ?: return emptyList()
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, raw.copyOf(12)))
            val json = JSONArray(String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8))
            buildList {
                for (i in 0 until json.length()) {
                    val o = json.getJSONObject(i)
                    val secret = o.getString("secret")
                    val models = mutableSetOf<String>()
                    o.optJSONArray("compatibleModels")?.let { arr ->
                        for (j in 0 until arr.length()) models.add(arr.getString(j))
                    }
                    val entry = ApiKeyEntry(
                        id = o.getString("id"),
                        label = o.optString("label", "API Key ${i + 1}"),
                        maskedKey = GeminiErrorClassifier.maskKey(secret),
                        enabled = o.optBoolean("enabled", true),
                        projectGroup = o.optString("projectGroup", ""),
                        validationStatus = runCatching {
                            KeyValidationStatus.valueOf(o.optString("validationStatus", "UNKNOWN"))
                        }.getOrDefault(KeyValidationStatus.UNKNOWN),
                        connectionStatus = KeyConnectionStatus.IDLE,
                        lastError = o.optString("lastError").ifEmpty { null },
                        compatibleModels = models,
                        totalRequests = o.optLong("totalRequests", 0),
                        successfulRequests = o.optLong("successfulRequests", 0),
                        failedRequests = o.optLong("failedRequests", 0),
                        rateLimitHits = o.optLong("rateLimitHits", 0),
                        avgLatencyMs = o.optDouble("avgLatencyMs", 0.0),
                        lastValidatedAtMs = o.optLong("lastValidatedAtMs", 0)
                    )
                    add(StoredKeyRecord(entry, secret))
                }
            }
        }.getOrDefault(emptyList())
    }

    override fun save(records: List<StoredKeyRecord>) {
        val arr = JSONArray()
        for (rec in records) {
            val e = rec.entry
            val models = JSONArray()
            e.compatibleModels.forEach { models.put(it) }
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("label", e.label)
                    .put("secret", rec.secret)
                    .put("enabled", e.enabled)
                    .put("projectGroup", e.projectGroup)
                    .put("validationStatus", e.validationStatus.name)
                    .put("lastError", e.lastError.orEmpty())
                    .put("compatibleModels", models)
                    .put("totalRequests", e.totalRequests)
                    .put("successfulRequests", e.successfulRequests)
                    .put("failedRequests", e.failedRequests)
                    .put("rateLimitHits", e.rateLimitHits)
                    .put("avgLatencyMs", e.avgLatencyMs)
                    .put("lastValidatedAtMs", e.lastValidatedAtMs)
            )
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val bytes = cipher.iv + cipher.doFinal(arr.toString().toByteArray(Charsets.UTF_8))
        prefs.edit().putString("payload", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }
}

/**
 * Thread-safe manager for an unlimited, dynamically editable pool of Gemini API keys.
 */
class GeminiKeyStore(private val backend: KeyStorageBackend) {
    private val lock = Any()
    private val records = mutableListOf<StoredKeyRecord>()
    private val listeners = mutableSetOf<() -> Unit>()

    init {
        records.addAll(backend.load())
    }

    fun addListener(listener: () -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        val copy = synchronized(lock) { listeners.toList() }
        copy.forEach { it() }
    }

    private fun persistLocked() {
        backend.save(records.toList())
    }

    val hasAnyKey: Boolean
        get() = synchronized(lock) { records.isNotEmpty() }

    val hasUsableKey: Boolean
        get() = synchronized(lock) {
            records.any { it.entry.enabled && it.entry.validationStatus != KeyValidationStatus.INVALID }
        }

    fun listEntries(): List<ApiKeyEntry> = synchronized(lock) { records.map { it.entry } }

    fun getSecret(id: String): String? = synchronized(lock) {
        records.firstOrNull { it.entry.id == id }?.secret
    }

    fun getAllSecrets(): List<String> = synchronized(lock) { records.map { it.secret } }

    fun addKey(rawSecret: String, label: String? = null, projectGroup: String = ""): ApiKeyEntry {
        val clean = rawSecret.trim()
        require(clean.isNotEmpty()) { "API key cannot be empty" }
        val entry = synchronized(lock) {
            // Prevent accidental exact duplicates.
            records.firstOrNull { it.secret == clean }?.let { return@synchronized it.entry }
            val nextNum = records.size + 1
            val created = ApiKeyEntry(
                label = label?.trim().takeUnless { it.isNullOrEmpty() } ?: "API Key $nextNum",
                maskedKey = GeminiErrorClassifier.maskKey(clean),
                projectGroup = projectGroup.trim()
            )
            records.add(StoredKeyRecord(created, clean))
            persistLocked()
            created
        }
        notifyListeners()
        return entry
    }

    fun updateKeySecret(id: String, newRawSecret: String): ApiKeyEntry? {
        val clean = newRawSecret.trim()
        require(clean.isNotEmpty()) { "API key cannot be empty" }
        val updated = synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return@synchronized null
            val old = records[idx].entry
            val next = old.copy(
                maskedKey = GeminiErrorClassifier.maskKey(clean),
                validationStatus = KeyValidationStatus.UNKNOWN,
                connectionStatus = if (old.enabled) KeyConnectionStatus.IDLE else KeyConnectionStatus.DISABLED,
                lastError = null,
                backoffUntilMs = 0L
            )
            records[idx] = StoredKeyRecord(next, clean)
            persistLocked()
            next
        }
        if (updated != null) notifyListeners()
        return updated
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val changed = synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return@synchronized false
            val old = records[idx].entry
            records[idx] = records[idx].copy(
                entry = old.copy(
                    enabled = enabled,
                    connectionStatus = if (enabled) KeyConnectionStatus.IDLE else KeyConnectionStatus.DISABLED
                )
            )
            persistLocked()
            true
        }
        if (changed) notifyListeners()
    }

    fun setProjectGroup(id: String, group: String) {
        val changed = synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return@synchronized false
            val old = records[idx].entry
            records[idx] = records[idx].copy(entry = old.copy(projectGroup = group.trim()))
            persistLocked()
            true
        }
        if (changed) notifyListeners()
    }

    fun removeKey(id: String): Boolean {
        val removed = synchronized(lock) {
            val ok = records.removeAll { it.entry.id == id }
            if (ok) persistLocked()
            ok
        }
        if (removed) notifyListeners()
        return removed
    }

    fun clearAll() {
        synchronized(lock) {
            records.clear()
            persistLocked()
        }
        notifyListeners()
    }

    fun updateValidation(
        id: String,
        status: KeyValidationStatus,
        error: String? = null,
        compatibleModels: Set<String>? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val changed = synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return@synchronized false
            val old = records[idx].entry
            val conn = when {
                !old.enabled -> KeyConnectionStatus.DISABLED
                status == KeyValidationStatus.VALID -> KeyConnectionStatus.IDLE
                status == KeyValidationStatus.QUOTA_LIMITED -> KeyConnectionStatus.BACKOFF
                status == KeyValidationStatus.INVALID || status == KeyValidationStatus.NETWORK_ERROR ||
                    status == KeyValidationStatus.UNSUPPORTED_MODEL -> KeyConnectionStatus.ERROR
                else -> old.connectionStatus
            }
            records[idx] = records[idx].copy(
                entry = old.copy(
                    validationStatus = status,
                    connectionStatus = conn,
                    lastError = error,
                    compatibleModels = compatibleModels ?: old.compatibleModels,
                    lastValidatedAtMs = nowMs
                )
            )
            persistLocked()
            true
        }
        if (changed) notifyListeners()
    }

    fun markRequestStarted(id: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return
            val old = records[idx].entry
            records[idx] = records[idx].copy(
                entry = old.copy(
                    activeRequests = old.activeRequests + 1,
                    totalRequests = old.totalRequests + 1,
                    lastUsedAtMs = nowMs,
                    connectionStatus = KeyConnectionStatus.ACTIVE
                )
            )
        }
        notifyListeners()
    }

    fun markRequestFinished(
        id: String,
        latencyMs: Long,
        error: ClassifiedGeminiError? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            val idx = records.indexOfFirst { it.entry.id == id }
            if (idx < 0) return
            val old = records[idx].entry
            val active = (old.activeRequests - 1).coerceAtLeast(0)
            val newEma = if (old.avgLatencyMs <= 0.0) latencyMs.toDouble()
            else old.avgLatencyMs * 0.7 + latencyMs * 0.3

            val next = if (error == null) {
                old.copy(
                    activeRequests = active,
                    successfulRequests = old.successfulRequests + 1,
                    avgLatencyMs = newEma,
                    lastError = null,
                    validationStatus = if (old.validationStatus == KeyValidationStatus.UNKNOWN)
                        KeyValidationStatus.VALID else old.validationStatus,
                    connectionStatus = if (active > 0) KeyConnectionStatus.ACTIVE else KeyConnectionStatus.IDLE
                )
            } else {
                val backoff = if (error.suggestedBackoffMs > 0) nowMs + error.suggestedBackoffMs else old.backoffUntilMs
                val valStatus = when (error.kind) {
                    GeminiErrorKind.INVALID_API_KEY -> KeyValidationStatus.INVALID
                    GeminiErrorKind.RATE_LIMITED, GeminiErrorKind.QUOTA_EXHAUSTED -> KeyValidationStatus.QUOTA_LIMITED
                    GeminiErrorKind.UNSUPPORTED_MODEL -> KeyValidationStatus.UNSUPPORTED_MODEL
                    else -> old.validationStatus
                }
                val connStatus = when {
                    !old.enabled -> KeyConnectionStatus.DISABLED
                    error.kind == GeminiErrorKind.RATE_LIMITED || error.kind == GeminiErrorKind.QUOTA_EXHAUSTED ->
                        KeyConnectionStatus.BACKOFF
                    error.kind == GeminiErrorKind.INVALID_API_KEY -> KeyConnectionStatus.ERROR
                    active > 0 -> KeyConnectionStatus.ACTIVE
                    else -> KeyConnectionStatus.IDLE
                }
                old.copy(
                    activeRequests = active,
                    failedRequests = old.failedRequests + 1,
                    rateLimitHits = old.rateLimitHits + if (error.kind == GeminiErrorKind.RATE_LIMITED ||
                        error.kind == GeminiErrorKind.QUOTA_EXHAUSTED) 1 else 0,
                    avgLatencyMs = newEma,
                    lastError = error.userMessage,
                    backoffUntilMs = backoff,
                    validationStatus = valStatus,
                    connectionStatus = connStatus
                )
            }
            records[idx] = records[idx].copy(entry = next)
            // Persist stats occasionally or on errors to minimize flash writes.
            if (error != null || next.successfulRequests % 5L == 0L) persistLocked()
        }
        notifyListeners()
    }
}
