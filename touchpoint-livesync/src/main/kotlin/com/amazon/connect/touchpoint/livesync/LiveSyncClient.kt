@file:OptIn(com.amazon.connect.touchpoint.core.InternalTouchpointApi::class)

package com.amazon.connect.touchpoint.livesync

import com.amazon.connect.touchpoint.core.TouchpointSecurityEvent
import com.amazon.connect.touchpoint.core.TouchpointSecurityEvents
import com.amazon.connect.touchpoint.livesync.internal.PayloadSchema
import java.util.UUID
import com.amazon.connect.touchpoint.core.DispatchChangeReason
import com.amazon.connect.touchpoint.core.DispatchState
import com.amazon.connect.touchpoint.core.LiveSyncControl
import com.amazon.connect.touchpoint.core.LiveSyncCredentialSource
import com.amazon.connect.touchpoint.core.LiveSyncCredentials
import com.amazon.connect.touchpoint.core.ReconnectionPolicy
import com.amazon.connect.touchpoint.core.SecureStore
import com.amazon.connect.touchpoint.core.TouchpointSession
import com.amazon.connect.touchpoint.livesync.internal.ContextPoster
import com.amazon.connect.touchpoint.livesync.internal.HttpRequestSpec
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncHttp
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncConversations
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncSessionKey
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncSleeper
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncTransport
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncTransportEvent
import com.amazon.connect.touchpoint.livesync.internal.LiveSyncTransportFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** State of the action socket. */
public sealed interface LiveSyncConnectionState {
    /** Created but not connected yet. */
    public data object Idle : LiveSyncConnectionState

    /** The first connection attempt is in flight. */
    public data object Connecting : LiveSyncConnectionState

    /** Connected; invocations are flowing and context is being delivered. */
    public data object Connected : LiveSyncConnectionState

    /** The socket dropped and is being reopened; [attempt] counts consecutive failures. */
    public data class Reconnecting(val attempt: Int) : LiveSyncConnectionState

    /** Closed, by [LiveSyncClient.disconnect] or because the policy allows no retries. */
    public data object Disconnected : LiveSyncConnectionState
}

/**
 * Keeps the app's state in sync with a parallel conversation: the dispatch gate a human agent
 * closes, the idle and stale-contact guards, navigation.
 *
 * A client opens a receive-only WebSocket to the Live Sync backend for one Amazon Connect contact,
 * tells the conversation engine what the app can currently do through [sendContext], and calls
 * [onAction] whenever the customer asks for one of those things.
 *
 * ```kotlin
 * val client = LiveSyncClient(
 *     LiveSyncConfiguration(region = "us-west-2", conversationId = contactId, channel = LiveSyncChannel.from(Locale.getDefault())),
 *     credentials = broker,           // a CredentialBroker; keys are fetched per connection
 *     consent = ConsentDecision.HELD, // nothing is posted until the customer grants it
 *     autoConnect = false,
 * )
 * client.onAction = { invocation ->
 *     when (invocation.action) {
 *         "set_contact_info" -> model.apply(invocation.decode<ContactInfo>())
 *         else -> Unit
 *     }
 * }
 * client.connect()
 * client.setConsent(ConsentDecision.GRANTED)   // from the consent sheet
 * ```
 *
 * The client's state is confined to one coroutine lane, so any thread may call it. [onAction] and
 * [onError] are delivered on [callbackDispatcher] — the main thread by
 * default, so a handler may touch view state directly — one at a time and in
 * arrival order.
 *
 * Call [close] when the conversation is over: there is no destructor to close the
 * socket for you.
 */
public class LiveSyncClient internal constructor(
    public val configuration: LiveSyncConfiguration,
    private val credentials: LiveSyncCredentialSource,
    consent: ConsentDecision,
    /**
     * Backoff between reconnect attempts. `maxAttempts` caps the *exponent*, not the number of tries:
     * Live Sync must never give up while the call may still be live, so after the cap every attempt
     * waits the capped delay (plus one-sided jitter) and tries again. `maxAttempts == 0` disables
     * reconnecting altogether.
     */
    public val reconnection: ReconnectionPolicy,
    autoConnect: Boolean,
    private val callbackDispatcher: CoroutineDispatcher,
    private val poster: ContextPoster,
    private val transports: LiveSyncTransportFactory,
    private val sleeper: LiveSyncSleeper,
    /**
     * How long a connected socket may stay silent before the client takes the backend's 300 s
     * connection lease to have lapsed and reconnects — the zombie socket. `null` disables the guard.
     */
    public val idleReconnectThreshold: Duration? = null,
    /**
     * How long a connected socket with context posted may stay silent before
     * [LiveSyncException.ContactMayBeStale] is reported: a stale `conversationId` gives a socket that
     * connects and delivers nothing, for ever. `null` disables it.
     */
    public val staleContactThreshold: Duration? = null,
    private val idleSleeper: LiveSyncSleeper = LiveSyncSleeper { delay(it) },
    sessionKeyStore: SecureStore? = null,
    private val registry: LiveSyncConversations = LiveSyncConversations.shared,
    /** How long a fresh connection's context posts wait for its session key. `null`: they don't. */
    private val keyWait: Duration? = KEY_WAIT,
    private val keyWaitSleeper: LiveSyncSleeper = LiveSyncSleeper { delay(it) },
    now: () -> Long = System::currentTimeMillis,
) : AutoCloseable,
    LiveSyncControl {
    /**
     * Creates a client and, unless [autoConnect] is `false`, immediately opens the action socket.
     *
     * @param credentials where the deployment and API keys come from — normally the `CredentialBroker`.
     *   Consulted on every connection attempt, so a rotated key reaches the next socket.
     * @param consent the customer's decision. Defaults to held: nothing is posted until granted.
     * @param autoConnect pass `false` to defer to [connect], for instance to attach [onAction] first.
     * @param callbackDispatcher where [onAction] and [onError] run. The main thread by default.
     * @param idleReconnectThreshold the zombie-socket guard; 240 s, under the backend's 300 s lease.
     *   `null`, zero or negative disables it: a zero guard would reconnect without pause, for ever.
     * @param staleContactThreshold the stale-contact diagnostic; 45 s, past an assistant's greeting.
     *   `null`, zero or negative disables it.
     * @param sessionKeyStore where the conversation's [sessionKey] is kept across an app relaunch:
     *   normally `AndroidStores.secureStore(context)`, which is Keystore-backed, device-only and outside
     *   backups. One item per contact, read back for up to 7 days. `null` keeps the key in memory
     *   only: after a relaunch the service must issue another, and it issues only a few per conversation.
     */
    public constructor(
        configuration: LiveSyncConfiguration,
        credentials: LiveSyncCredentialSource,
        consent: ConsentDecision = ConsentDecision.DEFAULT,
        reconnection: ReconnectionPolicy = ReconnectionPolicy.DEFAULT,
        autoConnect: Boolean = true,
        callbackDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        idleReconnectThreshold: Duration? = DEFAULT_IDLE_RECONNECT,
        staleContactThreshold: Duration? = DEFAULT_STALE_CONTACT,
        sessionKeyStore: SecureStore? = null,
    ) : this(
        configuration, credentials, consent, reconnection, autoConnect, callbackDispatcher,
        LiveSyncHttp.poster, LiveSyncHttp.transports, LiveSyncSleeper { delay(it) },
        idleReconnectThreshold, staleContactThreshold, LiveSyncSleeper { delay(it) }, sessionKeyStore,
    )

    // The conversation in the process-wide registry: the API host and the contact.
    private val conversationScope = "${configuration.apiHost}|${configuration.conversationId}"

    // The session key of this conversation, apart from the API credentials, shared by every client for
    // it in the process; see [LiveSyncSessionKey].
    private val sessionKeys = registry.sessionKey(conversationScope, configuration.conversationId, sessionKeyStore, now)

    /**
     * The session key the service issued for this conversation, or `null` before one arrives (and
     * always against a service that issues none).
     *
     * The SDK presents it itself on every request it makes. Read it only to present it on a Live Sync
     * request your app sends on its own, such as a Live Sync Script step, as the `nlx-session-key`
     * header: once a conversation has a key, the service may refuse such requests without it. It is a
     * bearer secret for the conversation: never log it, put it in a URL, or send it anywhere but the
     * Live Sync API.
     */
    public val sessionKey: String? get() = sessionKeys.current

    // What the registry sees of this client. Held here, weakly there: a client nobody keeps drops out.
    private val owner =
        object : LiveSyncConversations.Owner {
            override val isRunning: Boolean get() = synchronized(lock) { loop != null }

            override fun supersede() = this@LiveSyncClient.supersede()
        }

    // Set when a newer client for the same conversation took over: this one stays stopped while that one runs.
    @Volatile private var superseded = false

    // Counts opened sockets. A context post belongs to the connection it was scheduled on.
    @Volatile private var connectionCount = 0

    // Whether the socket being opened, and the one open now, were opened with a reconnect ticket.
    @Volatile private var nextConnectionUsesTicket = false
    @Volatile private var connectionUsesTicket = false

    // While a fresh connection waits for its session key, context posts wait for this. It completes when
    // the key arrives, after [keyWait], or with the connection.
    @Volatile private var keyHold: CompletableDeferred<Unit>? = null
    @Volatile private var keyHoldTimer: Job? = null

    // Consecutive 404s from the reconnect-ticket route.
    private var ticketNotFoundStreak = 0

    private val confined = Dispatchers.Default.limitedParallelism(1)

    // A failure that escapes everything below is reported, never left to crash the host.
    private val scope =
        CoroutineScope(SupervisorJob() + confined + CoroutineExceptionHandler { _, e -> if (e !is CancellationException) postError(LiveSyncException.SocketFailure(LiveSyncException.describe(e))) })

    private val mutableState = MutableStateFlow<LiveSyncConnectionState>(LiveSyncConnectionState.Idle)

    /** Current state of the action socket. */
    public val connectionState: StateFlow<LiveSyncConnectionState> = mutableState.asStateFlow()

    /**
     * Called on [callbackDispatcher] for every action the conversation engine invokes — the one place
     * the app decides what an action does. Let an `else` branch absorb names the app does not know.
     * An exception thrown here is reported to [onError] as [LiveSyncException.ActionHandlerFailed] and
     * never interrupts the socket.
     *
     * Only actions in the context last advertised reach it, each payload checked first on the device
     * against the schema advertised with it, as the Live Sync engine does not check. One that fails is
     * refused, counted ([LiveSyncDiagnostics.rejectedInvocations]), reported as
     * [LiveSyncException.InvalidPayload] and raised as a security event. The check is a JSON
     * Schema subset, fail-closed (see the security guide), which covers every schema the SDK
     * generates; a schema outside it is reported as [LiveSyncException.InvalidConfiguration] when it
     * is advertised. Keep an `else` branch anyway, and check business rules (an amount's ceiling, an
     * id that must exist) in the handler: the schema says what may come, not that it is true.
     */
    @Volatile public var onAction: ((LiveSyncActionInvocation) -> Unit)? = null

    /**
     * Called on [callbackDispatcher] for socket failures, unparseable frames, and exceptions thrown by
     * [onAction] — recoverable failures that happen outside any call the app made.
     */
    @Volatile public var onError: ((LiveSyncException) -> Unit)? = null

    /**
     * Called on [callbackDispatcher] when the client needs the app's context again: consent re-granted
     * after a denial cleared it (the grant may come from the SDK's own consent sheet). Until context is
     * sent, every invocation is refused as not advertised. A [TouchpointActionAggregator] built on this
     * client sets it to its [TouchpointActionAggregator.readvertise]; a host advertising by hand sets it
     * to send its current context again.
     */
    @Volatile public var onContextNeeded: (() -> Unit)? = null

    // Unbounded: an invocation is never dropped for a slow observer.
    // `null` is the end: teardown sends it, and every collector completes.
    private val invocationFlow = MutableSharedFlow<LiveSyncActionInvocation?>(extraBufferCapacity = Int.MAX_VALUE)

    /**
     * Every action invoked by the conversation engine, for observers that want the raw feed. [onAction]
     * is called whether or not anyone collects this. Hot: a collector sees what arrives after it starts,
     * in the collector's own context — unlike [onAction], not on [callbackDispatcher].
     */
    public val invocations: Flow<LiveSyncActionInvocation> =
        // Completes on teardown: a collector must not wait for ever on a client that is done.
        // Checked once subscribed, so a teardown can't fall between the check and the subscription:
        // before, it is seen here; after, its end marker reaches this collector.
        invocationFlow
            .onSubscription { if (tornDown) emit(null) }
            .transformWhile { invocation -> invocation?.let { emit(it) } != null }

    /**
     * Called for every `navigation` frame. They arrive whether or not the app advertised
     * destinations, so an app that does not navigate for the assistant can leave this `null`: the
     * frame is then counted in [diagnostics]. Gated as [onAction] is.
     */
    @Volatile public var onNavigation: ((LiveSyncNavigation) -> Unit)? = null

    /** Called whenever [dispatchState] changes, with why: an agent joining or leaving, or a call. Never silent. */
    @Volatile public var onDispatchStateChange: ((DispatchState, DispatchChangeReason?) -> Unit)? = null

    private val mutableDispatch = MutableStateFlow(DispatchState.ENABLED)

    /**
     * Whether invocations reach [onAction] right now: suspended while a human agent is on the
     * contact, and from a cold resume until the transcript is reconciled. One that arrives while
     * suspended is dropped and counted; one already inside [onAction] completes.
     */
    public val dispatchState: StateFlow<DispatchState> = mutableDispatch.asStateFlow()

    /**
     * Actions the customer must confirm before [onAction] hears them, by name: an invocation of
     * one is held as [pendingConfirmation] until [confirmPendingAction] or [cancelPendingAction]. A
     * [TouchpointActionAggregator] keeps this to what the screen declares `confirmationRequired`; a host
     * routing [onAction] by hand sets it. Replacing it drops a held invocation whose action is no longer
     * in it — its screen has gone.
     */
    public var confirmationRequirements: Map<String, ActionConfirmation>
        get() = requirements
        set(value) {
            requirements = value
            scope.launch(confined) { mutablePending.value?.let { if (it.action !in value) decline(it) } }
        }

    @Volatile private var requirements: Map<String, ActionConfirmation> = emptyMap()
    private val mutablePending = MutableStateFlow<PendingConfirmation?>(null)

    /**
     * The invocation held for the customer's answer, or `null`. Show it — [TouchpointActionConfirmation]
     * does — and call [confirmPendingAction] or [cancelPendingAction]. It goes, declined, if another
     * held action arrives meanwhile (the first stands), a human agent joins, consent is withdrawn or
     * the contact ends: nothing the customer allowed then runs later.
     */
    public val pendingConfirmation: StateFlow<PendingConfirmation?> = mutablePending.asStateFlow()

    /** The customer allowed the held invocation: [onAction] hears it now. */
    public suspend fun confirmPendingAction(): Unit =
        withContext(confined) {
            val held = mutablePending.value ?: return@withContext
            // Suspended meanwhile (an agent joined, a reconnect reconciling): declined, as on suspension.
            if (mutableDispatch.value != DispatchState.ENABLED) return@withContext decline(held)
            mutablePending.value = null
            // Checked again against what is advertised now: the screen may have moved on, or tightened
            // the schema, while the prompt was up. Refused, not declined: the customer allowed it.
            rejection(held.invocation)?.let { problem -> return@withContext reject(held.invocation, problem) }
            deliver(held.invocation)
        }

    /** The customer refused the held invocation: dropped, counted, and reported as declined. */
    public suspend fun cancelPendingAction(): Unit =
        withContext(confined) { mutablePending.value?.let { decline(it) } }

    /** Confined. Declined is declined however it came about: counted, told to [onError], and a security event. */
    private suspend fun decline(held: PendingConfirmation) {
        if (mutablePending.value?.id == held.id) mutablePending.value = null
        decline(held.action)
    }

    private suspend fun decline(action: String) {
        count { it.copy(declinedConfirmations = it.declinedConfirmations + 1) }
        TouchpointSecurityEvents.report(TouchpointSecurityEvent.LiveSyncActionDeclined(action))
        report(LiveSyncException.ActionHandlerFailed(action, "declined by user"))
    }

    private val mutableDiagnostics = MutableStateFlow(LiveSyncDiagnostics())

    /** What the client saw and did not act on. Diagnostic, not a contract. */
    public val diagnostics: StateFlow<LiveSyncDiagnostics> = mutableDiagnostics.asStateFlow()

    /** `true` once the stale-contact diagnostic has fired on this connection, until a frame arrives. */
    public val contactMayBeStale: Boolean get() = staleFired

    @Volatile private var staleFired = false
    private var hasReceivedFrame = false
    private var idleGuard: Job? = null
    private var staleWatch: Job? = null
    @Volatile private var idleReconnectPending = false
    @Volatile private var tornDown = false
    @Volatile private var resumeOnForeground = false

    /** The customer's consent decision. Every context POST is gated on [ConsentDecision.GRANTED]. */
    @Volatile public var consent: ConsentDecision = consent
        private set

    // Confined to [confined].
    private var reportedConsentDenied = false

    /**
     * The last context advertised, re-posted on every (re)connection: not because an unsubscribed POST
     * is discarded — the backend keeps context ~300 s regardless of any socket — but because the re-post
     * refreshes that lease, and because a command issued in reply needs a registered socket to land on.
     */
    private var advertisedContext = LiveSyncContext()
    private var hasContextToSend = false

    /** Whether a context is held and not yet posted. For tests of the consent gate. */
    internal suspend fun hasPendingContext(): Boolean = withContext(confined) { hasContextToSend }

    // The loop and the live transport, guarded by [lock]: connect/disconnect/close are synchronous.
    private val lock = Any()
    private var loop: Job? = null

    /**
     * Which loop is current. A loop clears [loop] on its way out only if it is still its own — the
     * proof of concept's defect was a loop that ended on its own and left the slot occupied, making
     * every later connect a silent no-op — and writes state only while it is current, so a loop that
     * [disconnect] superseded cannot announce itself connected afterwards.
     */
    private var generation = 0
    private var transport: LiveSyncTransport? = null
    private var closed = false

    @Volatile private var isConnected = false

    /**
     * Consecutive 401/403s on the context POST. The socket can open with a key the context API refuses
     * (the wrong kind of key, say); each refusal re-vends and reconnects, and without this the cycle
     * would repeat at network speed. It sets a floor on the backoff until a POST succeeds.
     */
    @Volatile private var authFailures = 0

    // Context POSTs one at a time, each carrying the latest context: a slower, older snapshot must
    // not land after a newer one and replace it on the backend.
    private val posting = Mutex()

    init {
        if (autoConnect) connect()
    }

    // region Connection

    /** Opens the action socket. Does nothing when already connecting or connected, or after [close]. */
    public fun connect() {
        // Read before taking this client's lock: another client's state is behind its own.
        val newer = registry.owner(conversationScope)?.takeIf { it !== owner && it.isRunning }
        synchronized(lock) {
            if (closed || tornDown || loop != null) return
            if (superseded && newer != null) return
            superseded = false
            val gen = ++generation
            loop = scope.launch { runLoop(gen) }
        }
        // Running first, then the claim: a host that reconnects the client it replaced finds this one
        // running, and that client's connect does nothing.
        registry.claim(conversationScope, owner)?.takeIf { it.isRunning }?.supersede()
    }

    // A newer client for this conversation took over.
    private fun supersede() {
        superseded = true
        resumeOnForeground = false
        disconnect()
        scope.launch { report(LiveSyncException.InvalidConfiguration("another Live Sync client for this conversation took over")) }
    }

    /**
     * Closes the action socket and stops reconnecting. The advertised context and [onAction] are kept,
     * so a later [connect] resumes where this left off.
     */
    public fun disconnect() {
        val dropped =
            synchronized(lock) {
                generation++
                loop?.cancel()
                loop = null
                isConnected = false
                idleReconnectPending = false
                mutableState.value = LiveSyncConnectionState.Disconnected
                transport.also { transport = null }
            }
        dropped?.close()
    }

    /** Disconnects for good: the socket is closed and no later [connect] opens another. */
    override fun close() {
        synchronized(lock) { closed = true }
        disconnect()
        registry.release(conversationScope, owner)
        cancelKeyHold()
        scope.cancel()
    }

    /**
     * Registers with [session] as its Live Sync control, so a human agent joining
     * suspends dispatch, and adopts the session's gate: a client made after a cold resume starts
     * suspended, not enabled.
     */
    public fun attach(session: TouchpointSession) {
        session.register(this)
        // Now, not when the session's lane gets to it: a frame arriving meanwhile must not slip through.
        // One atomic swap, as applyDispatch's: the session's own call landing meanwhile is not a second change.
        val reason = session.dispatchChangeReason
        if (session.dispatchState == DispatchState.SUSPENDED && mutableDispatch.getAndUpdate { DispatchState.SUSPENDED } != DispatchState.SUSPENDED) {
            onDispatchStateChange?.let { handler -> scope.launch { callback { handler(DispatchState.SUSPENDED, reason) } } }
        }
    }

    /**
     * Background: a resumable disconnect. Context and handlers are kept; the socket closes, as the
     * backend's lease lapses in the background anyway. [enterForeground] reconnects and replays.
     * Call both from the app's own lifecycle (`ProcessLifecycleOwner`'s stop and start):
     * the SDK does not observe it itself, as that would declare a component in the host's manifest.
     */
    public fun enterBackground() {
        if (tornDown) return
        resumeOnForeground = synchronized(lock) { loop != null }
        disconnect()
    }

    /** Foreground: reconnect if the client was running when it went to the background. */
    public fun enterForeground() {
        if (tornDown || !resumeOnForeground) return
        resumeOnForeground = false
        // A newer client took the conversation while this one was in the background: it keeps it.
        if (registry.owner(conversationScope)?.let { it !== owner && it.isRunning } == true) return
        connect()
    }

    /**
     * Full teardown: the contact has ended. Closes the socket, forgets the context and the
     * handlers, and makes every later [connect] a no-op. A new contact gets a new client. The session
     * calls this when the contact ends.
     */
    override suspend fun teardown() {
        tornDown = true
        resumeOnForeground = false
        disconnect()
        registry.release(conversationScope, owner)
        cancelKeyHold()
        // The contact has ended: its session key goes with it, from memory and the store, unless a newer
        // client for the same conversation runs on it. [close] keeps it, as a client is also closed to
        // be replaced by another for the same conversation.
        val anotherRuns = registry.owner(conversationScope)?.let { it !== owner && it.isRunning } == true
        if (!anotherRuns) sessionKeys.clear()
        withContext(confined) {
            advertisedContext = LiveSyncContext()
            hasContextToSend = false
            // Allowed after the contact ended, it would act for no one.
            mutablePending.value?.let { decline(it) }
        }
        onAction = null
        onNavigation = null
        onDispatchStateChange = null
        onError = null
        invocationFlow.tryEmit(null)
    }

    /**
     * Stops invocations reaching [onAction]: a human agent joined, or a cold resume has yet to
     * reconcile. The socket stays open — context keeps its lease — but nothing the assistant says
     * moves the app while a person is handling the customer.
     */
    override suspend fun suspendDispatch(reason: DispatchChangeReason) {
        // What the assistant asked for is not the person's to allow on its behalf.
        withContext(confined) { mutablePending.value?.let { decline(it) } }
        applyDispatch(DispatchState.SUSPENDED, reason)
    }

    /** Lets invocations through again: the last human agent left, or reconciliation found none. */
    override suspend fun resumeDispatch() {
        applyDispatch(DispatchState.ENABLED, null)
    }

    private suspend fun applyDispatch(
        state: DispatchState,
        reason: DispatchChangeReason?,
    ) {
        if (mutableDispatch.getAndUpdate { state } == state) return
        val handler = onDispatchStateChange ?: return
        callback { handler(state, reason) }
    }

    /**
     * Forces a fresh key: invalidates the source's cache and reconnects, because the key lives in the
     * socket URL and cannot reach a live socket any other way. Call this when the host backend has
     * rotated the Live Sync credentials.
     */
    public suspend fun rotateCredentials() {
        credentials.invalidateLiveSyncCredentials()
        restart()
    }

    private fun restart() {
        val wasRunning = synchronized(lock) { loop != null }
        disconnect()
        if (wasRunning) connect()
    }

    /**
     * Records the customer's decision. Granting flushes any held context; denying closes the socket and
     * clears what was advertised (revocation is immediate).
     */
    public suspend fun setConsent(decision: ConsentDecision): Unit =
        withContext(confined) {
            if (decision == consent) return@withContext
            consent = decision
            reportedConsentDenied = false
            when (decision) {
                ConsentDecision.GRANTED -> {
                    if (isConnected) sendPendingContext()
                    // A denial cleared what was advertised: ask for the screen's actions again. Until
                    // they come, every invocation is refused as not advertised.
                    if (!hasContextToSend) onContextNeeded?.let { needed -> callback { needed() } }
                }
                ConsentDecision.DENIED -> {
                    advertisedContext = LiveSyncContext()
                    hasContextToSend = false
                    mutablePending.value?.let { decline(it) }
                    disconnect()
                    // The host hears the decision's effect once, now — not on a later sendContext.
                    reportedConsentDenied = true
                    report(LiveSyncException.ConsentNotGranted())
                }
                ConsentDecision.HELD -> Unit
            }
        }

    private fun current(gen: Int): Boolean = synchronized(lock) { gen == generation }

    private fun setState(
        gen: Int,
        state: LiveSyncConnectionState,
    ) {
        synchronized(lock) { if (gen == generation) mutableState.value = state }
    }

    private fun setConnected(
        gen: Int,
        connected: Boolean,
    ) {
        synchronized(lock) {
            if (gen != generation) return
            isConnected = connected
            if (connected) mutableState.value = LiveSyncConnectionState.Connected
        }
    }

    private suspend fun runLoop(gen: Int) {
        var attempt = 0
        // Whether a refused handshake has had its first API-key refresh since a socket last opened, and
        // how many refusals came since the last refresh.
        var handshakeRefreshed = false
        var refusalsSinceRefresh = 0

        // Returns false when the loop should stop: cancelled, or the policy allows no retries at all.
        // Otherwise it keeps trying for ever at the capped delay: a dropped socket must not end the
        // assistant's ability to help while the call is still going.
        suspend fun backOff(): Boolean {
            if (reconnection.maxAttempts <= 0) return false
            attempt += 1
            setState(gen, LiveSyncConnectionState.Reconnecting(attempt))
            sleeper.sleep(reconnection.delay(minOf(maxOf(attempt, authFailures), reconnection.maxAttempts)))
            return currentCoroutineContext().isActive && current(gen)
        }

        try {
            while (currentCoroutineContext().isActive && current(gen)) {
                // A held session key means this is a reconnect: a fresh single-use ticket goes with it.
                // Without one the service would spend a spare key on this connection.
                var ticket: String? = null
                val heldKey = sessionKeys.get()
                if (heldKey != null) {
                    when (val outcome = fetchReconnectTicket(heldKey)) {
                        is TicketOutcome.Ticket -> ticket = outcome.value
                        TicketOutcome.None -> Unit
                        TicketOutcome.RetryLater -> {
                            if (!backOff()) break
                            continue
                        }
                        is TicketOutcome.Failed -> {
                            // A configuration error: it cannot heal by waiting.
                            report(outcome.error)
                            setState(gen, LiveSyncConnectionState.Disconnected)
                            return
                        }
                    }
                }
                val request =
                    try {
                        makeSocketRequest(ticket)
                    } catch (e: LiveSyncException) {
                        report(e)
                        // A configuration error cannot heal by waiting; a vend failure can.
                        if (e is LiveSyncException.InvalidConfiguration) {
                            setState(gen, LiveSyncConnectionState.Disconnected)
                            return
                        }
                        if (!backOff()) break
                        continue
                    }
                nextConnectionUsesTicket = ticket != null
                setState(gen, if (attempt == 0) LiveSyncConnectionState.Connecting else LiveSyncConnectionState.Reconnecting(attempt))
                val socket = transports.makeTransport()
                val previous =
                    synchronized(lock) {
                        if (gen != generation) null.also { socket.close() } else transport.also { transport = socket }
                    }
                previous?.close()
                if (!current(gen)) return
                try {
                    val events =
                        try {
                            socket.open(request)
                        } catch (e: Exception) {
                            // An HTTP client can refuse a request outright (a header it will not send):
                            // a failed attempt, never the end of the loop.
                            report(LiveSyncException.SocketFailure(LiveSyncException.describe(e)))
                            null
                        }
                    events?.collect { event ->
                        // The session key first, even on a loop that is stopping: the service counts it as
                        // delivered, so dropping it would leave the conversation locked to a key nobody
                        // holds. It is the service's, not a command, and not the assistant's activity: it
                        // resets neither the backoff nor the stale-contact watch.
                        if (event is LiveSyncTransportEvent.Text && consumeSessionKey(event.text)) {
                            if (!current(gen)) socket.close()
                            return@collect
                        }
                        if (!current(gen)) {
                            socket.close()
                            return@collect
                        }
                        when (event) {
                            LiveSyncTransportEvent.Opened -> {
                                handshakeRefreshed = false
                                refusalsSinceRefresh = 0
                                hasReceivedFrame = false
                                connectionCount += 1
                                connectionUsesTicket = nextConnectionUsesTicket
                                setConnected(gen, true)
                                restartIdleGuard(socket)
                                startKeyHoldIfNeeded()
                                val connection = connectionCount
                                // Not on the socket's lane while a key is awaited: the key comes on it.
                                if (keyHold != null) scope.launch { sendPendingContext(connection) } else sendPendingContext(connection)
                            }
                            is LiveSyncTransportEvent.Text -> {
                                // The backoff resets on a frame, not the handshake: a server that
                                // accepts and drops at once must not be retried at the first delay for ever.
                                attempt = 0
                                hasReceivedFrame = true
                                staleFired = false
                                stopStaleWatch()
                                restartIdleGuard(socket)
                                ingest(event.text)
                            }
                        }
                    }
                } finally {
                    // However the collection ended — even by something escaping it — the socket goes
                    // with it: an abandoned one would keep receiving with nobody to close it.
                    socket.close()
                    synchronized(lock) { if (transport === socket) transport = null }
                    setConnected(gen, false)
                    cancelKeyHold()
                    stopIdleGuard()
                    stopStaleWatch()
                }
                if (!currentCoroutineContext().isActive || !current(gen)) return
                // The idle guard closed a quiet socket on purpose: reconnect at once, no backoff. Not if
                // the socket failed for a reason of its own meanwhile: that is reported, and backed off.
                // A policy that allows no reconnects allows this one neither.
                val idleClose = idleReconnectPending && socket.terminationError == null && reconnection.maxAttempts > 0
                idleReconnectPending = false
                if (idleClose) {
                    attempt = 0
                    continue
                }
                var retryNow = false
                val error = socket.terminationError
                if (error is LiveSyncException.HttpFailure && error.statusCode == FORBIDDEN) {
                    // The same 403 answers a bad API key, a bad session key and an unknown conversation:
                    // refresh the API key once and retry at once. After that, back off like any other
                    // failure, refreshing again only on every [REFUSALS_PER_REFRESH]th refusal until a
                    // socket opens: an unknown conversation can become known (a chat page may connect
                    // before the service has the conversation), a key the host rotated after the first
                    // refresh is still picked up, and a refusal a fresh key cannot fix never hammers the
                    // host's backend. Live Sync must not give up while the call may still be live.
                    if (handshakeRefreshed) {
                        report(error)
                        refusalsSinceRefresh += 1
                        if (refusalsSinceRefresh >= REFUSALS_PER_REFRESH) {
                            refusalsSinceRefresh = 0
                            credentials.invalidateLiveSyncCredentials()
                        }
                    } else {
                        handshakeRefreshed = true
                        refusalsSinceRefresh = 0
                        credentials.invalidateLiveSyncCredentials()
                        retryNow = true
                    }
                } else if (error != null) {
                    report(error)
                    // A refused handshake means the key is dead: drop it, so the retry vends afresh.
                    if (error is LiveSyncException.HttpFailure && error.statusCode == UNAUTHORIZED) credentials.invalidateLiveSyncCredentials()
                }
                if (retryNow) continue
                if (!backOff()) break
            }
            setState(gen, LiveSyncConnectionState.Disconnected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Nothing above should throw; if something does, the loop ends visibly, not silently.
            report(LiveSyncException.SocketFailure(LiveSyncException.describe(e)))
            setState(gen, LiveSyncConnectionState.Disconnected)
        } finally {
            synchronized(lock) { if (gen == generation) loop = null }
        }
    }

    internal suspend fun makeSocketRequest(ticket: String? = null): HttpRequestSpec {
        val creds = vendCredentials()
        configuration.validate(creds)
        // No Origin: the proof of concept sent a hardcoded one the backend never required (defect 4).
        val headers = buildMap {
            put("Cache-Control", "no-cache")
            put("Pragma", "no-cache")
            configuration.userAgent?.let { put("User-Agent", it) }
        }
        return HttpRequestSpec(configuration.socketUrl(creds, ticket), headers)
    }

    private sealed interface TicketOutcome {
        /** Connect with this ticket. */
        data class Ticket(val value: String) : TicketOutcome

        /** The key was dropped: connect without a ticket, which lets the service issue another. */
        data object None : TicketOutcome

        /** A passing failure, already reported: back off, keep the key, ask again next attempt. */
        data object RetryLater : TicketOutcome

        /** A configuration error: the loop stops. */
        data class Failed(val error: LiveSyncException) : TicketOutcome
    }

    /**
     * Exchanges the session key for a single-use reconnect ticket, valid for 30 s, fetched fresh before
     * every connect and never kept: `POST /nlu/c/<deploymentKey>/connect-<language>/reconnect-ticket`
     * with `{conversationId}`.
     *
     * - A 403 refreshes the API key once and asks again; a second means the service no longer takes this
     *   key, which is dropped. A 401 refreshes once too, then backs off and keeps the key.
     * - A 400 or an unreadable answer is asked again once, then the key is dropped: neither heals.
     * - A 404 backs off; a second in a row drops the key (a service without the route).
     * - A 429, a 5xx and a network failure back off and keep the key.
     *
     * Nothing reported carries the response body: the success body is the ticket.
     */
    private suspend fun fetchReconnectTicket(key: String): TicketOutcome {
        var refreshed = false
        var retried = false
        while (true) {
            val (status, body) =
                try {
                    sendTicketRequest(key)
                } catch (e: LiveSyncException) {
                    if (e is LiveSyncException.InvalidConfiguration) return TicketOutcome.Failed(e)
                    report(e)
                    return TicketOutcome.RetryLater
                }
            if (status != NOT_FOUND) ticketNotFoundStreak = 0
            when (status) {
                HTTP_OK -> {
                    val ticket =
                        try {
                            ((Json.parseToJsonElement(body.orEmpty()) as? JsonObject)?.get("ticket") as? JsonPrimitive)?.takeIf { it.isString }?.content
                        } catch (e: Exception) {
                            null
                        }
                    if (ticket != null && LiveSyncSessionKey.isWellFormed(ticket)) return TicketOutcome.Ticket(ticket)
                    if (!retried) {
                        retried = true
                        continue
                    }
                    return dropSessionKey(LiveSyncException.RequestFailed("the reconnect ticket request was not accepted"))
                }
                UNAUTHORIZED, FORBIDDEN -> {
                    if (!refreshed) {
                        refreshed = true
                        credentials.invalidateLiveSyncCredentials()
                        continue
                    }
                    // A 401 speaks of the API key, not the session key: keep the key and try later.
                    if (status == UNAUTHORIZED) {
                        report(LiveSyncException.HttpFailure(status, null))
                        return TicketOutcome.RetryLater
                    }
                    return dropSessionKey(LiveSyncException.HttpFailure(status, null))
                }
                NOT_FOUND -> {
                    ticketNotFoundStreak += 1
                    if (ticketNotFoundStreak < 2) {
                        report(LiveSyncException.HttpFailure(status, null))
                        return TicketOutcome.RetryLater
                    }
                    ticketNotFoundStreak = 0
                    return dropSessionKey(LiveSyncException.HttpFailure(status, null))
                }
                BAD_REQUEST -> {
                    if (!retried) {
                        retried = true
                        continue
                    }
                    return dropSessionKey(LiveSyncException.RequestFailed("the reconnect ticket request was not accepted"))
                }
                else -> {
                    report(LiveSyncException.HttpFailure(status, null))
                    return TicketOutcome.RetryLater
                }
            }
        }
    }

    private suspend fun sendTicketRequest(key: String): Pair<Int, String?> {
        val creds = vendCredentials()
        configuration.validate(creds)
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("nlx-api-key", creds.apiKey)
            put("nlx-session-key", key)
            configuration.userAgent?.let { put("User-Agent", it) }
        }
        return send(HttpRequestSpec(configuration.reconnectTicketUrl(creds), headers, buildJsonObject { put("conversationId", configuration.conversationId) }.toString()))
    }

    // The service no longer takes this key: forget it, and connect without a ticket.
    private suspend fun dropSessionKey(reason: LiveSyncException): TicketOutcome {
        sessionKeys.clear()
        report(reason)
        return TicketOutcome.None
    }

    // A connection opened without a ticket is issued a key, pushed shortly after the socket opens. The
    // service may refuse context posted before it arrives, so posts wait for it, unless this service has
    // already shown it issues none.
    private fun startKeyHoldIfNeeded() {
        cancelKeyHold()
        val wait = keyWait ?: return
        if (connectionUsesTicket || sessionKeys.current != null || registry.expectsNoKey(configuration.apiHost, configuration.conversationId)) return
        val hold = CompletableDeferred<Unit>()
        val connection = connectionCount
        keyHold = hold
        keyHoldTimer =
            scope.launch {
                keyWaitSleeper.sleep(wait)
                if (keyHold === hold && connectionCount == connection && isConnected && sessionKeys.current == null) {
                    registry.noteNoKey(configuration.apiHost, configuration.conversationId)
                }
                if (keyHold === hold) keyHold = null
                hold.complete(Unit)
            }
    }

    private fun cancelKeyHold() {
        keyHoldTimer?.cancel()
        keyHoldTimer = null
        keyHold?.complete(Unit)
        keyHold = null
    }

    /**
     * Handles the server's `liveSyncSessionKey` frame — not a command, so it never reaches dispatch.
     * Returns whether [text] was one. A key for another conversation, a malformed one, or one after
     * [teardown] is ignored.
     */
    private suspend fun consumeSessionKey(text: String): Boolean {
        if (!text.contains(SESSION_KEY_CLASSIFICATION)) return false
        val envelope = try { Json.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null } ?: return false
        fun string(key: String) = (envelope[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (string("classification") != SESSION_KEY_CLASSIFICATION) return false
        val key = string("sessionKey")
        if (tornDown || key == null || string("conversationId") != configuration.conversationId || !LiveSyncSessionKey.isWellFormed(key)) return true
        sessionKeys.put(key)
        registry.noteKey(configuration.apiHost)
        cancelKeyHold()
        return true
    }

    private suspend fun vendCredentials(): LiveSyncCredentials =
        try {
            credentials.liveSyncCredentials()
        } catch (e: CancellationException) {
            // Ours propagates; a source that raises one while we are active failed.
            if (!currentCoroutineContext().isActive) throw e
            throw LiveSyncException.CredentialVendingFailed(LiveSyncException.describe(e))
        } catch (e: Exception) {
            throw LiveSyncException.CredentialVendingFailed(LiveSyncException.describe(e))
        }

    // endregion

    // region Context

    /**
     * Advertises what the app can currently do. Replaces whatever was advertised before rather than
     * merging into it. While the socket is not open, or consent is not granted, the context is stored
     * and posted once both hold — so this returns without a request in that case.
     *
     * @throws LiveSyncException when the request fails or is rejected.
     */
    public suspend fun sendContext(context: LiveSyncContext): Unit =
        withContext(confined) {
            reportUnusableSchemas(context)
            advertisedContext = context
            hasContextToSend = true
            if (!consentAllowsPosting() || !isConnected) return@withContext
            try {
                postContext()
            } catch (e: LiveSyncException) {
                refused(e)
                throw e
            }
        }

    /** Advertises what the app can currently do, without building a [LiveSyncContext] first. */
    public suspend fun sendContext(
        scopes: List<String>? = null,
        actions: List<LiveSyncAction> = emptyList(),
    ): Unit = sendContext(LiveSyncContext(actions, scopes))

    /** The consent gate. [ConsentDecision.DENIED] is reported once per decision, not per call. */
    private suspend fun consentAllowsPosting(): Boolean =
        when (consent) {
            ConsentDecision.GRANTED -> true
            ConsentDecision.HELD -> false
            ConsentDecision.DENIED -> {
                if (!reportedConsentDenied) {
                    reportedConsentDenied = true
                    report(LiveSyncException.ConsentNotGranted())
                }
                false
            }
        }

    private suspend fun sendPendingContext(connection: Int = connectionCount) {
        if (!hasContextToSend || !consentAllowsPosting()) return
        keyHold?.await()
        // A post for a connection that ended is dropped: the context is replayed on the next.
        if (connection != connectionCount || !isConnected || tornDown) return
        try {
            postContext()
        } catch (e: LiveSyncException) {
            report(e)
            refused(e)
        }
    }

    /**
     * The key was refused (401): rotated or revoked. Drop the cached one and end the socket, which
     * hands it to the loop's backoff — growing with repeated refusals — and a fresh vend. A 403 has
     * already had its one refresh and retry in [sendRefreshingOnce], and is not retried again.
     */
    private suspend fun refused(e: LiveSyncException) {
        if (e is LiveSyncException.HttpFailure && e.statusCode == UNAUTHORIZED) {
            authFailures += 1
            credentials.invalidateLiveSyncCredentials()
            synchronized(lock) { transport }?.close()
        }
    }

    /** `POST /nlu/c/<deploymentKey>/connect-<language>/context`, authenticated with `nlx-api-key`. */
    internal suspend fun makeContextRequest(): HttpRequestSpec {
        val creds = vendCredentials()
        configuration.validate(creds)
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("nlx-api-key", creds.apiKey)
            sessionKeys.get()?.let { put("nlx-session-key", it) }
            configuration.userAgent?.let { put("User-Agent", it) }
        }
        return HttpRequestSpec(configuration.contextUrl(creds), headers, contextRequestBody())
    }

    internal suspend fun postContext() {
        keyHold?.let { hold ->
            hold.await()
            // The connection ended while the post waited for its key: the context is replayed on the next.
            if (!isConnected) return
        }
        postContextLocked()
    }

    private suspend fun postContextLocked(): Unit =
        posting.withLock {
            // A post that consent stopped is not a success: nothing was sent to go stale.
            if (!postContextNow()) return@withLock
            authFailures = 0
            armStaleWatch()
        }

    /** Whether the context was posted: `false` when consent changed during the vend. */
    private suspend fun postContextNow(): Boolean {
        // A 403 on a post sent before the key arrived is sent again with the key, without an API-key refresh.
        val sentKey = sessionKeys.current
        val (status, body) =
            sendRefreshingOnce(refresh = { sentKey != null || sessionKeys.current == null }) {
                val request = makeContextRequest()
                // The vend can take a while: a denial that landed meanwhile still stops this post.
                if (consent != ConsentDecision.GRANTED) null else request
            } ?: return false
        if (status !in 200..299) throw LiveSyncException.HttpFailure(status, body)
        return true
    }

    /**
     * Posts the request [build] makes. The server answers a bad API key, a bad session key and an unknown
     * conversation with the same 403, so a 403 refreshes the API key once and posts again, and a second 403
     * is returned as it is: one request never refreshes twice. Returns `null` when [build] sent nothing.
     */
    private suspend fun sendRefreshingOnce(
        refresh: () -> Boolean = { true },
        build: suspend () -> HttpRequestSpec?,
    ): Pair<Int, String?>? {
        var response = send(build() ?: return null)
        if (response.first == FORBIDDEN) {
            if (refresh()) credentials.invalidateLiveSyncCredentials()
            response = send(build() ?: return null)
        }
        return response
    }

    private suspend fun send(request: HttpRequestSpec): Pair<Int, String?> =
        try {
            poster.post(request)
        } catch (e: LiveSyncException) {
            throw e
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LiveSyncException.RequestFailed(LiveSyncException.describe(e))
        } catch (e: Exception) {
            throw LiveSyncException.RequestFailed(LiveSyncException.describe(e))
        }

    /** `{ conversationId, context: { "nlx:vpContext": … } }`. */
    internal fun contextRequestBody(): String =
        buildJsonObject {
            put("conversationId", configuration.conversationId)
            put("context", JsonObject(mapOf("nlx:vpContext" to advertisedContext.voicePlusContext())))
        }.toString()

    // endregion

    // region Invocations

    /** Parses one socket frame and dispatches it. For tests and for apps with their own transport. */
    internal suspend fun ingest(text: String) {
        val frame =
            try {
                LiveSyncInboundFrame.decode(text)
            } catch (e: LiveSyncException) {
                report(e)
                return
            }
        when (frame) {
            is LiveSyncInboundFrame.Custom -> dispatch(frame.invocation)
            is LiveSyncInboundFrame.Navigation -> {
                val handler = onNavigation
                if (handler != null && mutableDispatch.value == DispatchState.ENABLED) {
                    callback {
                        // Again after the hop, as for an action: a suspension landing meanwhile holds it back.
                        if (mutableDispatch.value == DispatchState.ENABLED) {
                            handler(frame.navigation)
                        } else {
                            count { it.copy(unhandledNavigationFrames = it.unhandledNavigationFrames + 1) }
                        }
                    }
                } else {
                    count { it.copy(unhandledNavigationFrames = it.unhandledNavigationFrames + 1) }
                }
            }
            LiveSyncInboundFrame.Input -> count { it.copy(droppedInputFrames = it.droppedInputFrames + 1) }
            LiveSyncInboundFrame.Note -> count { it.copy(noteFrames = it.noteFrames + 1) }
            LiveSyncInboundFrame.Unknown -> Unit
        }
    }

    private suspend fun dispatch(invocation: LiveSyncActionInvocation) {
        // While a human agent is on the contact nothing the assistant says moves the app — the
        // flow included, which is a dispatch path of another shape.
        if (mutableDispatch.value != DispatchState.ENABLED) {
            count { it.copy(suppressedInvocations = it.suppressedInvocations + 1) }
            return
        }
        // The service does not hold the engine to the schema the app declared, so the device does,
        // before the customer is asked and before any handler, raw-JSON ones included.
        rejection(invocation)?.let { problem ->
            reject(invocation, problem)
            return
        }
        // Held for the customer, and kept from the flow too until they allow it. One at a time:
        // a second ask while the first waits is declined, and the first stands.
        val confirmation = requirements[invocation.action]
        if (confirmation != null) {
            if (mutablePending.value != null) {
                decline(invocation.action)
            } else {
                mutablePending.value = PendingConfirmation(UUID.randomUUID(), invocation.action, confirmation.actionDescription, confirmation.message, invocation)
            }
            return
        }
        deliver(invocation)
    }

    /** An engine-supplied name, reported only if it looks like an action's. */
    private fun reportableName(name: String): String =
        name.takeIf { n -> n.length in 1..MAX_ACTION_NAME && n.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' } } ?: "<unnamed>"

    /** Confined. Why [invocation] may not run, or `null`: a keyword and a pointer, never a value. */
    private fun rejection(invocation: LiveSyncActionInvocation): String? {
        val declared = advertisedContext.actions.firstOrNull { it.name == invocation.action } ?: return "not in the advertised context"
        val schema =
            declared.schema
                // Advertised without parameters: the engine has nothing to send.
                ?: return if ((invocation.payload as? JsonObject)?.isEmpty() == true) null else "parameters for an action advertised without a schema"
        return PayloadSchema.validate(invocation.payload, schema)?.toString()
    }

    /** Confined. Refused, never declined: counted, told to [onError], and a security event. */
    private suspend fun reject(
        invocation: LiveSyncActionInvocation,
        problem: String,
    ) {
        val name = reportableName(invocation.action)
        count { it.copy(rejectedInvocations = it.rejectedInvocations + 1) }
        TouchpointSecurityEvents.report(TouchpointSecurityEvent.LiveSyncPayloadRejected(name))
        report(LiveSyncException.InvalidPayload(name, problem))
    }

    /** Schema problems already told to the host, so a re-advertise does not repeat them. */
    private val reportedSchemaProblems = HashSet<String>()

    /**
     * Confined. An action whose schema is outside the subset, or that the engine rewrites, can never
     * run: say so when it is advertised, once per action and problem.
     */
    private suspend fun reportUnusableSchemas(context: LiveSyncContext) {
        for (action in context.actions) {
            val schema = action.schema ?: continue
            val problems = mutableListOf<String>()
            PayloadSchema.unsupportedKeyword(schema)?.let { problems += "schema for ${action.name} uses $it; its invocations will be rejected" }
            PayloadSchema.backendUnwrappedProperty(schema)?.let {
                problems += "schema for ${action.name} has a top-level property named $it, which the Live Sync engine unwraps; its invocations may be rejected"
            }
            PayloadSchema.engineRewrite(schema)?.let {
                problems += "schema for ${action.name} has ${it.description}, which the Live Sync engine always sends as a string" +
                    if (it.admitsString) "" else "; its invocations will be rejected"
            }
            for (problem in problems) if (reportedSchemaProblems.add(problem)) report(LiveSyncException.InvalidConfiguration(problem))
        }
    }

    /** Confined. To [onAction] and the flow: an invocation that needs nothing more, or one the customer allowed. */
    private suspend fun deliver(invocation: LiveSyncActionInvocation) {
        val handler = onAction
        if (handler == null) {
            invocationFlow.tryEmit(invocation)
            return
        }
        val failure =
            withContext(callbackDispatcher) {
                // Again here: a suspension landing during the hop must hold this one back too — from
                // the flow as well, so the flow, the handler and the count agree.
                if (mutableDispatch.value != DispatchState.ENABLED) {
                    count { it.copy(suppressedInvocations = it.suppressedInvocations + 1) }
                    return@withContext null
                }
                invocationFlow.tryEmit(invocation)
                try {
                    handler(invocation)
                    null
                } catch (e: Throwable) {
                    // Only our own cancellation stays cancellation: one the handler raised while
                    // we are active — a cancelled future, a timeout of its own — is the handler failing,
                    // as is an Error such as TODO(). Neither may end the socket.
                    if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                    e
                }
            }
        failure?.let { report(LiveSyncException.ActionHandlerFailed(invocation.action, LiveSyncException.describe(it))) }
    }

    private fun count(update: (LiveSyncDiagnostics) -> LiveSyncDiagnostics) {
        mutableDiagnostics.update(update)
    }

    /** A host callback on [callbackDispatcher]; what it throws is dropped, never the socket's end. */
    private suspend fun callback(block: () -> Unit) {
        withContext(callbackDispatcher) {
            try {
                block()
            } catch (e: Throwable) {
                if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            }
        }
    }

    // region Guards

    /**
     * (Re)arms the idle guard. The backend renews its connection lease only when it delivers a
     * command, so a socket quiet past the lease is healthy to TCP and useless; there is no ping, and
     * the one remedy is to reconnect before the lease lapses.
     */
    private fun restartIdleGuard(socket: LiveSyncTransport) {
        stopIdleGuard()
        val threshold = idleReconnectThreshold?.takeIf { it.isPositive() } ?: return
        idleGuard =
            scope.launch {
                idleSleeper.sleep(threshold)
                if (!isConnected) return@launch
                count { it.copy(idleReconnects = it.idleReconnects + 1) }
                idleReconnectPending = true
                socket.close() // ends the stream; the loop reconnects at once
            }
    }

    private fun stopIdleGuard() {
        idleGuard?.cancel()
        idleGuard = null
    }

    /**
     * Armed once context is posted on a live socket with nothing received yet. Reported once until a
     * frame arrives, not once per connection: a quiet contact that reconnects is the same quiet contact.
     */
    private fun armStaleWatch() {
        val threshold = staleContactThreshold?.takeIf { it.isPositive() } ?: return
        if (!isConnected || hasReceivedFrame || staleFired || staleWatch != null) return
        staleWatch =
            scope.launch {
                idleSleeper.sleep(threshold)
                if (!isConnected || hasReceivedFrame) return@launch
                staleFired = true
                count { it.copy(staleContactWarnings = it.staleContactWarnings + 1) }
                report(LiveSyncException.ContactMayBeStale(threshold))
            }
    }

    private fun stopStaleWatch() {
        staleWatch?.cancel()
        staleWatch = null
    }

    // endregion

    private suspend fun report(error: LiveSyncException) {
        val handler = onError ?: return
        withContext(callbackDispatcher) {
            try {
                handler(error)
            } catch (e: Throwable) {
                if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                // An error handler that throws has nowhere left to report to.
            }
        }
    }

    /**
     * [report] for a caller that cannot suspend: through the client's own lane, so it keeps the
     * delivery order and stops with [close] — never a detached scope.
     */
    private fun postError(error: LiveSyncException) {
        scope.launch { report(error) }
    }

    // endregion

    public companion object {
        /** Under the backend's 300 s connection lease. */
        public val DEFAULT_IDLE_RECONNECT: Duration = 240.seconds

        /** Long enough for the assistant to finish its greeting, short enough to matter on a call. */
        public val DEFAULT_STALE_CONTACT: Duration = 45.seconds

        private const val MAX_ACTION_NAME = 64
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val HTTP_OK = 200
        private const val BAD_REQUEST = 400
        private const val NOT_FOUND = 404

        /** After the first refresh, a still-refused handshake refreshes the API key on every this-many-th refusal. */
        internal const val REFUSALS_PER_REFRESH = 5

        /** How long a fresh connection waits for its key. The service pushes it shortly after the socket opens, retrying for about two seconds. */
        internal val KEY_WAIT: Duration = 2500.milliseconds
        private const val SESSION_KEY_CLASSIFICATION = "liveSyncSessionKey"
    }
}

/** What a [LiveSyncClient] saw and did not act on. Diagnostic, not a contract. */
public data class LiveSyncDiagnostics(
    /** `input` frames, which nothing can act on while nothing advertises fields. */
    val droppedInputFrames: Int = 0,
    /** `navigation` frames that arrived with no [LiveSyncClient.onNavigation], or while suspended. */
    val unhandledNavigationFrames: Int = 0,
    /** Invocations that arrived while dispatch was suspended. */
    val suppressedInvocations: Int = 0,
    /** Invocations of a `confirmationRequired` action that never ran: refused, a second ask, or dropped by an end. */
    val declinedConfirmations: Int = 0,
    /** Invocations refused on the device before any handler: not advertised, or not what the declared schema allows. */
    val rejectedInvocations: Int = 0,
    /** Lines the assistant spoke, delivered on the action socket. */
    val noteFrames: Int = 0,
    /** Times the idle guard closed a socket gone quiet past the lease. */
    val idleReconnects: Int = 0,
    /** Times the stale-contact diagnostic fired. */
    val staleContactWarnings: Int = 0,
)

/** What the customer is shown for an action they must confirm: what it does, and the app's own words for it, if any. */
public data class ActionConfirmation(
    val actionDescription: String,
    val message: String? = null,
)

/**
 * An invocation held for the customer's answer: the [action], what it does ([actionDescription]),
 * and the app's [message] for it, if any. The payload stays inside the SDK.
 */
public class PendingConfirmation internal constructor(
    public val id: UUID,
    public val action: String,
    public val actionDescription: String,
    public val message: String?,
    internal val invocation: LiveSyncActionInvocation,
) {
    override fun toString(): String = "PendingConfirmation(action=$action)"
}
