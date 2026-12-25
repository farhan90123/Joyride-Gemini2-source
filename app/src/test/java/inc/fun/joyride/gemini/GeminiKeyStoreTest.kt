package inc.`fun`.joyride.gemini

import org.junit.Assert.*
import org.junit.Test

class InMemoryKeyStorage : KeyStorageBackend {
    private var data: List<StoredKeyRecord> = emptyList()
    override fun load(): List<StoredKeyRecord> = data
    override fun save(records: List<StoredKeyRecord>) { data = records.toList() }
}

class GeminiKeyStoreTest {

    @Test
    fun supportsUnlimitedDynamicAddAndRemove() {
        val backend = InMemoryKeyStorage()
        val store = GeminiKeyStore(backend)
        assertFalse(store.hasAnyKey)

        // Add 10 keys (proving no hardcoded limit of 3).
        val added = (1..10).map { i -> store.addKey("test-api-key-value-$i") }
        assertEquals(10, store.listEntries().size)
        assertTrue(store.hasUsableKey)

        // Duplicate key is ignored rather than duplicated.
        val dup = store.addKey("test-api-key-value-1")
        assertEquals(added.first().id, dup.id)
        assertEquals(10, store.listEntries().size)

        // Remove middle key.
        assertTrue(store.removeKey(added[4].id))
        assertEquals(9, store.listEntries().size)

        // Persistence across reload.
        val reloaded = GeminiKeyStore(backend)
        assertEquals(9, reloaded.listEntries().size)
    }

    @Test
    fun masksKeysAndTracksEnableDisableAndReplace() {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        val entry = store.addKey("TestSecretKey1234567890ABCD")
        assertEquals("Test••••ABCD", entry.maskedKey)
        assertFalse(entry.toString().contains("SecretKey"))

        store.setEnabled(entry.id, false)
        assertFalse(store.hasUsableKey)
        assertEquals(KeyConnectionStatus.DISABLED, store.listEntries().first().connectionStatus)

        store.setEnabled(entry.id, true)
        assertTrue(store.hasUsableKey)

        val replaced = store.updateKeySecret(entry.id, "TestNewSecretKey99999999WXYZ")
        assertNotNull(replaced)
        assertEquals("Test••••WXYZ", replaced!!.maskedKey)
        assertEquals(KeyValidationStatus.UNKNOWN, replaced.validationStatus)
    }
}
