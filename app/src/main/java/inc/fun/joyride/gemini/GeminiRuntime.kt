package inc.`fun`.joyride.gemini

import android.content.Context

/**
 * Application-scoped singleton providing the shared Gemini key store, HTTP client,
 * adaptive multi-key scheduler, and user preferences.
 */
object GeminiRuntime {
    @Volatile private var keyStoreInstance: GeminiKeyStore? = null
    @Volatile private var prefsInstance: GeminiPreferences? = null
    @Volatile private var httpInstance: GeminiHttpClient? = null
    @Volatile private var schedulerInstance: AdaptiveApiScheduler? = null

    fun keyStore(context: Context): GeminiKeyStore =
        keyStoreInstance ?: synchronized(this) {
            keyStoreInstance ?: GeminiKeyStore(AndroidEncryptedKeyStorage(context.applicationContext))
                .also { keyStoreInstance = it }
        }

    fun preferences(context: Context): GeminiPreferences =
        prefsInstance ?: synchronized(this) {
            prefsInstance ?: GeminiPreferences(context.applicationContext)
                .also { prefsInstance = it }
        }

    fun httpClient(): GeminiHttpClient =
        httpInstance ?: synchronized(this) {
            httpInstance ?: GeminiHttpClient().also { httpInstance = it }
        }

    fun scheduler(context: Context): AdaptiveApiScheduler =
        schedulerInstance ?: synchronized(this) {
            schedulerInstance ?: AdaptiveApiScheduler(
                keyStore = keyStore(context),
                transport = httpClient()
            ).also { schedulerInstance = it }
        }

    /** Pick the best currently usable raw API key for Live API WebSocket sessions. */
    fun bestLiveApiKey(context: Context): Pair<ApiKeyEntry, String>? {
        val store = keyStore(context)
        val now = System.currentTimeMillis()
        val entry = store.listEntries()
            .filter {
                it.enabled && it.validationStatus != KeyValidationStatus.INVALID && it.backoffUntilMs <= now
            }
            .minByOrNull { it.activeRequests * 1000.0 + it.avgLatencyMs }
            ?: return null
        val secret = store.getSecret(entry.id) ?: return null
        return entry to secret
    }
}
