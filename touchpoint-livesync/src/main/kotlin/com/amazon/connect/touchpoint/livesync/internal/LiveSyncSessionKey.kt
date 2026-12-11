package com.amazon.connect.touchpoint.livesync.internal

import com.amazon.connect.touchpoint.core.SecureStore
import com.amazon.connect.touchpoint.core.SecureStoreAccessibility
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The Live Sync session key of one conversation: held in memory for the life of the client, so a
 * reconnect while the device is locked still has it, and in [store] (the Keystore-backed secure store,
 * device-only and outside backups) so an app relaunch in the same conversation can read it back.
 * Kept apart from the API credentials, which the host's credential source owns.
 *
 * The store holds one key at a time, with a pointer naming its conversation: a client for a different
 * conversation deletes the previous one's key when it first looks. A store that fails (a locked device,
 * no Keystore) leaves the key memory-only; nothing here ever logs or reports the key.
 */
internal class LiveSyncSessionKey(private val conversationId: String, private val store: SecureStore?) {
    private val mutex = Mutex()
    private var key: String? = null
    private var loaded = false

    /**
     * The key held for this conversation, read from the store until a read succeeds; `null` when there
     * is none. A failed read (the device still locked after a relaunch, say) is tried again next time.
     */
    suspend fun get(): String? =
        mutex.withLock {
            if (!loaded) {
                val read = load()
                if (read.succeeded) {
                    loaded = true
                    key = read.value
                }
            }
            key
        }

    /** Replaces the held key, in memory and in the store. */
    suspend fun put(newKey: String) {
        mutex.withLock {
            loaded = true
            key = newKey
            quietly {
                store?.set(entry(conversationId), newKey.toByteArray(Charsets.UTF_8), SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY)
                store?.set(POINTER, conversationId.toByteArray(Charsets.UTF_8), SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY)
            }
        }
    }

    /** Forgets the key, in memory and in the store. */
    suspend fun clear() {
        mutex.withLock {
            loaded = true
            key = null
            quietly {
                store?.delete(entry(conversationId))
                store?.delete(POINTER)
            }
        }
    }

    private class Read(val succeeded: Boolean, val value: String?)

    private suspend fun load(): Read {
        val store = store ?: return Read(succeeded = true, value = null)
        return try {
            val owner = store.get(POINTER)?.toString(Charsets.UTF_8)
            if (owner != null && owner != conversationId) {
                // The store still holds another conversation's key: that conversation is over.
                store.delete(entry(owner))
                store.delete(POINTER)
                Read(succeeded = true, value = null)
            } else {
                Read(succeeded = true, value = store.get(entry(conversationId))?.toString(Charsets.UTF_8)?.takeIf { isWellFormed(it) })
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Read(succeeded = false, value = null)
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The store is unavailable (the device is locked, say): the key stays in memory only.
        }
    }

    companion object {
        private const val POINTER = "livesync.sessionKey.conversation"
        private val TOKEN = Regex("[A-Za-z0-9_-]{43}")

        private fun entry(conversationId: String) = "livesync.sessionKey.$conversationId"

        /** A key or ticket is 43 base64url characters; anything else is refused before it reaches a header or URL. */
        fun isWellFormed(value: String): Boolean = TOKEN.matches(value)
    }
}
