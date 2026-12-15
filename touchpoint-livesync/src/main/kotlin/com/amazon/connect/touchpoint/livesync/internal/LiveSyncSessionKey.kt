package com.amazon.connect.touchpoint.livesync.internal

import com.amazon.connect.touchpoint.core.SecureStore
import com.amazon.connect.touchpoint.core.SecureStoreAccessibility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.lang.ref.WeakReference

/**
 * Live Sync state shared by every client in the process: which client runs each conversation's
 * socket, and the session key the service issued for it.
 *
 * A conversation is the API host and the contact ID. Two clients for one contact would each take the
 * socket back from the other (the service keeps only the newest socket and may close the older one),
 * so a newer client takes over and the older one stops. A key one client received is the key every
 * client for that conversation presents, so a client made to replace another doesn't spend a spare key.
 *
 * [Owner] is what a client exposes to the registry; the registry holds owners weakly.
 */
internal class LiveSyncConversations {
    interface Owner {
        val isRunning: Boolean

        fun supersede()
    }

    private val lock = Any()
    private val owners = mutableMapOf<String, WeakReference<Owner>>()
    private val keys = mutableMapOf<String, LiveSyncSessionKey>()

    // Hosts where connections for two different conversations waited for a key and none came: an older
    // service, or one that issues none. Later connections there don't wait until a key arrives again.
    // One conversation isn't enough: the service can decline one (it doesn't know it yet, or its spare
    // keys are used up) and still issue keys.
    private val hostsWithoutKeys = mutableSetOf<String>()
    private val keylessConversations = mutableMapOf<String, MutableSet<String>>()

    fun owner(conversation: String): Owner? = synchronized(lock) { owners[conversation]?.get() }

    /** Makes [client] the owner, and returns the previous one if another is still alive. */
    fun claim(
        conversation: String,
        client: Owner,
    ): Owner? =
        synchronized(lock) {
            val previous = owners[conversation]?.get()
            owners[conversation] = WeakReference(client)
            previous?.takeIf { it !== client }
        }

    /** Gives up ownership, if [client] still holds it. */
    fun release(
        conversation: String,
        client: Owner,
    ) {
        synchronized(lock) { if (owners[conversation]?.get() === client) owners.remove(conversation) }
    }

    /** The one key holder for a conversation. A client that brings a store lends it to a holder made without one. */
    fun sessionKey(
        conversation: String,
        conversationId: String,
        store: SecureStore?,
        now: () -> Long,
    ): LiveSyncSessionKey =
        synchronized(lock) {
            keys[conversation]?.also { it.adopt(store) } ?: LiveSyncSessionKey(conversationId, store, now).also { keys[conversation] = it }
        }

    /**
     * Whether a connection for [conversation] to [host] need not wait for a key: the host has shown it
     * issues none, or this conversation already waited in vain (a later key is still taken).
     */
    fun expectsNoKey(
        host: String,
        conversation: String,
    ): Boolean = synchronized(lock) { host in hostsWithoutKeys || keylessConversations[host]?.contains(conversation) == true }

    fun noteNoKey(
        host: String,
        conversation: String,
    ) {
        synchronized(lock) {
            val keyless = keylessConversations.getOrPut(host) { mutableSetOf() }
            keyless += conversation
            if (keyless.size >= 2) hostsWithoutKeys += host
        }
    }

    fun noteKey(host: String) {
        synchronized(lock) {
            hostsWithoutKeys -= host
            keylessConversations -= host
        }
    }

    // Holds secrets: describes none of them.
    override fun toString(): String = "LiveSyncConversations"

    companion object {
        /** The registry every client uses unless a test gives its own. */
        val shared: LiveSyncConversations = LiveSyncConversations()
    }
}

/**
 * One conversation's session key: in memory for the life of the process and, with a store, in a
 * [SecureStore] item that survives a relaunch.
 *
 * The item is `livesync.sessionKey.v1.<contact ID>`, written [SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY]:
 * the key and when it was saved. Read, an item older than [MAXIMUM_AGE_MS] (or dated more than
 * [CLOCK_SKEW_MS] in the future) is taken as absent and deleted: the service has forgotten the
 * conversation by then. A read that fails (the device is locked) is tried again on the next connection
 * rather than taken as "no key". A store that fails to write leaves the key in memory only.
 */
internal class LiveSyncSessionKey(
    conversationId: String,
    private var store: SecureStore?,
    private val now: () -> Long,
) {
    private val item = "livesync.sessionKey.v1.$conversationId"
    private val mutex = Mutex()
    private var loaded = store == null

    // A store adopted while a key was held: the key is written there on the next read.
    @Volatile private var pendingWrite = false

    /** The key held now, without reading the store. */
    @Volatile var current: String? = null
        private set

    /** Takes [newStore] if this holder has none yet, so the key it holds, or later reads, is kept there. */
    fun adopt(newStore: SecureStore?) {
        synchronized(this) {
            if (store != null || newStore == null) return
            store = newStore
            // A key already held is written on its next put; until then the holder reads the store once.
            if (current == null) loaded = false else pendingWrite = true
        }
    }


    /** The key, reading the store first if nothing is held and no read has succeeded yet. */
    suspend fun get(): String? =
        mutex.withLock {
            val store = synchronized(this) { store }
            current?.let { held ->
                if (pendingWrite && store != null) {
                    pendingWrite = false
                    write(store, held)
                }
                return@withLock held
            }
            if (!loaded && store != null) load(store)
            current
        }

    /** Holds [newKey] for this conversation, in memory and in the store. */
    suspend fun put(newKey: String) {
        mutex.withLock {
            loaded = true
            current = newKey
            pendingWrite = false
            synchronized(this) { store }?.let { write(it, newKey) }
        }
    }

    /** Forgets the key, in memory and in the store. */
    suspend fun clear() {
        mutex.withLock {
            loaded = true
            current = null
            pendingWrite = false
            synchronized(this) { store }?.let { s -> quietly { s.delete(item) } }
        }
    }

    private suspend fun load(store: SecureStore) {
        val bytes =
            try {
                store.get(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return // the device is locked, say: tried again next time
            }
        loaded = true
        bytes ?: return
        val record = try { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject } catch (e: Exception) { null }
        val key = (record?.get("sessionKey") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val savedAt = (record?.get("savedAt") as? JsonPrimitive)?.longOrNull
        if (key != null && savedAt != null && isWellFormed(key)) {
            val age = now() - savedAt
            if (age < MAXIMUM_AGE_MS && age > -CLOCK_SKEW_MS) {
                current = key
                return
            }
        }
        quietly { store.delete(item) }
    }

    private suspend fun write(
        store: SecureStore,
        key: String,
    ) {
        val record = buildJsonObject {
            put("sessionKey", key)
            put("savedAt", now())
        }.toString()
        quietly { store.set(item, record.toByteArray(Charsets.UTF_8), SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY) }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The store is unavailable (the device is locked, say): the key stays in memory only.
        }
    }

    // Holds a secret: describes none of it.
    override fun toString(): String = "LiveSyncSessionKey"

    companion object {
        /** A stored key older than this is the service's no longer. */
        const val MAXIMUM_AGE_MS: Long = 7L * 24 * 3600 * 1000

        /** How far in the future a saved time may be before it is distrusted (a clock corrected since). */
        const val CLOCK_SKEW_MS: Long = 24L * 3600 * 1000

        private val TOKEN = Regex("[A-Za-z0-9_-]{32,512}")

        /** Keys and tickets: base64url, and a length well inside what a header and a URL take. */
        fun isWellFormed(value: String): Boolean = TOKEN.matches(value)

        /** The store item for [conversationId]. Tests only. */
        fun itemFor(conversationId: String): String = "livesync.sessionKey.v1.$conversationId"
    }
}
