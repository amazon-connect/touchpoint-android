package com.amazon.connect.touchpoint.livesync

import com.amazon.connect.touchpoint.core.InMemorySecureStore
import com.amazon.connect.touchpoint.core.SecureStore
import com.amazon.connect.touchpoint.core.SecureStoreAccessibility
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncSessionKey
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"
private const val NEW_KEY = "nnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnnn"
private const val TICKET_1 = "111111111111111111111111111111111111111111_"
private const val TICKET_2 = "222222222222222222222222222222222222222222_"
private const val CONVERSATION = "4411ca47-96d8-4bc8-88d8-1b7a6a1dcd98"
private const val STORE_ENTRY = "livesync.sessionKey.$CONVERSATION"

private fun keyFrame(
    key: String = KEY,
    conversationId: String = CONVERSATION,
) = """{"classification":"liveSyncSessionKey","conversationId":"$conversationId","sessionKey":"$key"}"""

private fun ticketBody(ticket: String) = """{"ticket":"$ticket"}"""

private suspend fun connected(
    client: LiveSyncClient,
    transports: FakeTransportFactory,
    n: Int = 1,
): FakeTransport {
    client.connect()
    val socket = assertNotNull(transports.waitFor(n))
    socket.opened()
    assertTrue(eventually { client.connectionState.value == LiveSyncConnectionState.Connected })
    return socket
}

private fun ticketRequests(poster: FakePoster) = synchronized(poster.requests) { poster.requests.filter { it.url.endsWith("/reconnect-ticket") } }

class LiveSyncSessionKeyTest {
    @Test
    fun `every connect declares protocol 2 and keeps the existing parameters`() =
        runBlocking {
            val q = query(makeTestClient().makeSocketRequest().url)
            assertEquals("2", q["protocol"])
            assertNull(q["ticket"])
            assertEquals("voice-plus", q["type"])
            assertEquals("test-api-key-placeholder", q["apiKey"])
        }

    @Test
    fun `the key frame is consumed and stored, never dispatched, and sent on the context POST`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            val store = InMemorySecureStore()
            val client = makeTestClient(transports = transports, poster = poster, sessionKeyStore = store)
            val actions = Collections.synchronizedList(mutableListOf<String>())
            val errors = Collections.synchronizedList(mutableListOf<LiveSyncException>())
            client.onAction = { actions += it.action }
            client.onError = { errors += it }
            val socket = connected(client, transports)
            assertNull(poster.requests.firstOrNull()?.headers?.get("nlx-session-key"))
            socket.frame(keyFrame())
            assertTrue(eventually { store.get(STORE_ENTRY) != null })
            assertEquals(KEY, store.get(STORE_ENTRY)!!.toString(Charsets.UTF_8))
            assertEquals(listOf(SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY), store.allAccessibility().distinct())
            client.sendContext(scopes = listOf("accounts"))
            val request = poster.requests.last()
            assertEquals(KEY, request.headers["nlx-session-key"])
            assertFalse(KEY in request.url)
            assertFalse(KEY in request.toString())
            assertTrue(actions.isEmpty())
            assertTrue(errors.isEmpty())
            assertEquals(LiveSyncDiagnostics(), client.diagnostics.value)
            client.close()
        }

    @Test
    fun `a key frame for another conversation is ignored, and a newer key replaces the stored one`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            val store = InMemorySecureStore()
            val client = makeTestClient(transports = transports, poster = poster, sessionKeyStore = store)
            val socket = connected(client, transports)
            socket.frame(keyFrame(conversationId = "someone-elses-conversation"))
            socket.frame("""{"classification":"liveSyncSessionKey","conversationId":"$CONVERSATION","sessionKey":"too-short"}""")
            socket.frame("""{"classification":"navigation","action":"page_next"}""") // a later frame: the earlier ones are processed
            assertTrue(eventually { client.diagnostics.value.unhandledNavigationFrames == 1 })
            client.sendContext(scopes = listOf("a"))
            assertNull(poster.requests.last().headers["nlx-session-key"])
            assertNull(store.get(STORE_ENTRY))
            socket.frame(keyFrame())
            socket.frame(keyFrame(NEW_KEY))
            assertTrue(eventually { store.get(STORE_ENTRY)?.toString(Charsets.UTF_8) == NEW_KEY })
            client.sendContext(scopes = listOf("b"))
            assertEquals(NEW_KEY, poster.requests.last().headers["nlx-session-key"])
            client.close()
        }

    @Test
    fun `a reconnect fetches a fresh ticket first and connects with it and protocol 2`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            poster.ticketAnswers += 200 to ticketBody(TICKET_1)
            poster.ticketAnswers += 200 to ticketBody(TICKET_2)
            val client = makeTestClient(transports = transports, poster = poster)
            val first = connected(client, transports)
            assertNull(first.query()["ticket"]) // the first connect of a conversation has no key to use
            assertEquals("2", first.query()["protocol"])
            first.frame(keyFrame())
            first.end()
            val second = assertNotNull(transports.waitFor(2))
            assertEquals(TICKET_1, second.query()["ticket"])
            assertEquals("2", second.query()["protocol"])
            assertEquals("test-api-key-placeholder", second.query()["apiKey"])
            val ticketRequest = ticketRequests(poster).single()
            assertEquals(configuration().apiHost, URI(ticketRequest.url).host)
            assertEquals("/nlu/c/deployment-key/connect-en-US/reconnect-ticket", URI(ticketRequest.url).path)
            assertEquals("application/json", ticketRequest.headers["Content-Type"])
            assertEquals("test-api-key-placeholder", ticketRequest.headers["nlx-api-key"])
            assertEquals(KEY, ticketRequest.headers["nlx-session-key"])
            assertEquals(CONVERSATION, Json.parseToJsonElement(ticketRequest.body!!).jsonObject["conversationId"]!!.jsonPrimitive.content)
            assertFalse(KEY in ticketRequest.url)
            // Every connect gets its own ticket: never the last one again.
            second.opened()
            second.end()
            assertEquals(TICKET_2, assertNotNull(transports.waitFor(3)).query()["ticket"])
            assertEquals(2, ticketRequests(poster).size)
            client.close()
        }

    @Test
    fun `a 403 from reconnect-ticket drops the key and connects without a ticket`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            val store = InMemorySecureStore()
            val credentials = FakeCredentialSource()
            val client = makeTestClient(transports = transports, poster = poster, credentials = credentials, sessionKeyStore = store)
            val errors = Collections.synchronizedList(mutableListOf<LiveSyncException>())
            client.onError = { errors += it }
            val first = connected(client, transports)
            first.frame(keyFrame())
            assertTrue(eventually { store.get(STORE_ENTRY) != null })
            poster.ticketAnswers += 403 to null
            poster.ticketAnswers += 403 to null
            first.end()
            val second = assertNotNull(transports.waitFor(2))
            assertNull(second.query()["ticket"])
            assertEquals("2", second.query()["protocol"])
            assertEquals(2, ticketRequests(poster).size) // one API-key refresh and one retry, no more
            assertEquals(1, credentials.invalidations)
            assertNull(store.get(STORE_ENTRY))
            assertTrue(errors.any { it == LiveSyncException.HttpFailure(403, null) })
            // No key is held now: the next reconnect asks for no ticket.
            second.opened()
            second.end()
            assertNull(assertNotNull(transports.waitFor(3)).query()["ticket"])
            assertEquals(2, ticketRequests(poster).size)
            client.close()
        }

    @Test
    fun `a 429, a 5xx or a network failure on reconnect-ticket is a failed attempt, retried with backoff`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            val sleeper = ManualSleeper()
            val store = InMemorySecureStore()
            val client = makeTestClient(transports = transports, poster = poster, sleeper = sleeper, sessionKeyStore = store)
            val first = connected(client, transports)
            first.frame(keyFrame())
            assertTrue(eventually { store.get(STORE_ENTRY) != null })
            poster.ticketAnswers += 429 to null
            poster.ticketAnswers += 503 to null
            poster.ticketAnswers += 200 to ticketBody(TICKET_1)
            first.end()
            val second = assertNotNull(transports.waitFor(2))
            assertEquals(TICKET_1, second.query()["ticket"])
            assertEquals(2, transports.count) // no socket was opened for the failed attempts
            assertTrue(sleeper.slept.size >= 2)
            assertNotNull(store.get(STORE_ENTRY)) // a transient failure keeps the key
            client.close()
        }

    @Test
    fun `a context POST refused with 403 refreshes the API key once, retries once and surfaces the error`() =
        runBlocking {
            val credentials = FakeCredentialSource()
            val poster = FakePoster(403, """{"message":"Forbidden"}""")
            val transports = FakeTransportFactory()
            val client = makeTestClient(credentials = credentials, poster = poster, transports = transports)
            val socket = connected(client, transports)
            val e = runCatching { client.sendContext(scopes = listOf("a")) }.exceptionOrNull()
            assertIs<LiveSyncException.HttpFailure>(e)
            assertEquals(403, e.statusCode)
            assertEquals(1, credentials.invalidations)
            assertEquals(2, poster.requests.count { it.url.endsWith("/context") })
            assertFalse(socket.closed) // no reconnect cycle either
            assertEquals(1, transports.count)
            client.close()
        }

    @Test
    fun `a handshake refused with 403 refreshes the API key once, retries at once, then backs off without refreshing again`() =
        runBlocking {
            val credentials = FakeCredentialSource()
            val transports = FakeTransportFactory()
            val sleeper = ManualSleeper()
            val errors = Collections.synchronizedList(mutableListOf<LiveSyncException>())
            val client = makeTestClient(credentials = credentials, transports = transports, sleeper = sleeper)
            client.onError = { errors += it }
            client.connect()
            assertNotNull(transports.waitFor(1)).end(LiveSyncException.HttpFailure(403, null))
            val retry = assertNotNull(transports.waitFor(2), "no retry after a refreshed key")
            assertTrue(sleeper.slept.isEmpty(), "the refreshed retry must not wait for the backoff")
            retry.end(LiveSyncException.HttpFailure(403, null))
            val backedOff = assertNotNull(transports.waitFor(3), "a second refusal must back off and retry, not give up")
            assertEquals(1, sleeper.slept.size)
            backedOff.end(LiveSyncException.HttpFailure(403, null))
            assertNotNull(transports.waitFor(4))
            assertEquals(1, credentials.invalidations)
            assertEquals(List(2) { LiveSyncException.HttpFailure(403, null) }, errors.toList().take(2))
            assertTrue(client.connectionState.value != LiveSyncConnectionState.Disconnected)
            client.close()
        }

    @Test
    fun `without a key message everything works as before - no header, no ticket, no extra request`() =
        runBlocking {
            val transports = FakeTransportFactory()
            val poster = FakePoster()
            val client = makeTestClient(transports = transports, poster = poster)
            val first = connected(client, transports)
            client.sendContext(scopes = listOf("a"))
            assertNull(poster.requests.last().headers["nlx-session-key"])
            first.end()
            val second = assertNotNull(transports.waitFor(2))
            assertNull(second.query()["ticket"])
            assertEquals("2", second.query()["protocol"])
            assertTrue(ticketRequests(poster).isEmpty())
            client.close()
        }

    @Test
    fun `a relaunched client reads the stored key, and a different conversation or a teardown deletes it`() =
        runBlocking {
            val store = InMemorySecureStore()
            val firstTransports = FakeTransportFactory()
            val first = makeTestClient(transports = firstTransports, sessionKeyStore = store)
            connected(first, firstTransports).frame(keyFrame())
            assertTrue(eventually { store.get(STORE_ENTRY) != null })
            first.close() // closed to be replaced, as an app relaunch does: the conversation goes on
            assertNotNull(store.get(STORE_ENTRY))

            val poster = FakePoster()
            poster.ticketAnswers += 200 to ticketBody(TICKET_1)
            val transports = FakeTransportFactory()
            val relaunched = makeTestClient(transports = transports, poster = poster, sessionKeyStore = store)
            relaunched.connect()
            assertEquals(TICKET_1, assertNotNull(transports.waitFor(1)).query()["ticket"])
            relaunched.teardown()
            assertNull(store.get(STORE_ENTRY))
            relaunched.close()

            // A key left behind for another conversation is deleted when this one starts.
            store.set(STORE_ENTRY, KEY.toByteArray(), SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY)
            store.set("livesync.sessionKey.conversation", CONVERSATION.toByteArray(), SecureStoreAccessibility.WHEN_UNLOCKED_THIS_DEVICE_ONLY)
            val otherTransports = FakeTransportFactory()
            val other = makeTestClient(transports = otherTransports, configuration = testConfiguration.copy(conversationId = "another-conversation"), sessionKeyStore = store)
            other.connect()
            assertNull(assertNotNull(otherTransports.waitFor(1)).query()["ticket"])
            assertNull(store.get(STORE_ENTRY))
            other.close()
        }

    @Test
    fun `a failed read of the stored key is tried again instead of being taken as no key`() =
        runBlocking {
            val conversationId = configuration().conversationId
            val backing = InMemorySecureStore()
            val stored = "A".repeat(43)
            LiveSyncSessionKey(conversationId, backing).put(stored)
            // A store that fails its first read (the device still locked after a relaunch), then works.
            var failuresLeft = 1
            val flaky =
                object : SecureStore {
                    override suspend fun get(key: String): ByteArray? {
                        if (failuresLeft > 0) {
                            failuresLeft--
                            throw IllegalStateException("locked")
                        }
                        return backing.get(key)
                    }

                    override suspend fun set(key: String, value: ByteArray, accessibility: SecureStoreAccessibility) =
                        backing.set(key, value, accessibility)

                    override suspend fun delete(key: String) = backing.delete(key)
                }
            val relaunched = LiveSyncSessionKey(conversationId, flaky)
            assertNull(relaunched.get())
            assertEquals(stored, relaunched.get())
        }

    private suspend fun delay50() = kotlinx.coroutines.delay(50)

    private fun configuration() = testConfiguration
}
