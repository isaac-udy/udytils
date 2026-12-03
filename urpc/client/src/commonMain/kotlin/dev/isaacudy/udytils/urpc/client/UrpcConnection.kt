package dev.isaacudy.udytils.urpc.client

import kotlin.coroutines.CoroutineContext
import dev.isaacudy.udytils.coroutines.LaunchContext
import dev.isaacudy.udytils.error.ErrorMessage
import dev.isaacudy.udytils.urpc.BidirectionalServiceDescriptor
import dev.isaacudy.udytils.urpc.ServiceException
import dev.isaacudy.udytils.urpc.StreamingServiceDescriptor
import dev.isaacudy.udytils.urpc.UrpcCallContext
import dev.isaacudy.udytils.urpc.UrpcCallKind
import dev.isaacudy.udytils.urpc.UrpcClientInterceptor
import dev.isaacudy.udytils.urpc.URPC_PING_WIRE_NAME
import dev.isaacudy.udytils.urpc.URPC_PROBE_STATUS
import dev.isaacudy.udytils.urpc.UrpcConnectionRejectedException
import dev.isaacudy.udytils.urpc.UrpcConnectionStatus
import dev.isaacudy.udytils.urpc.UrpcFrame
import dev.isaacudy.udytils.urpc.UrpcLogger
import dev.isaacudy.udytils.urpc.serviceFunctionJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlin.random.Random

/** Thrown into a call's flow when the shared connection drops and the call can't be resumed. */
class UrpcConnectionClosedException : RuntimeException("urpc connection closed")

/**
 * Thrown by a [UrpcConnectionTransport] when the server closed the connection with close
 * code 4008 (idle timeout). The connection manager treats this as a clean close and resets
 * backoff so the next reconnect is immediate.
 */
class UrpcIdleDisconnectException : RuntimeException("urpc server idle disconnect")

/**
 * The raw single-connection transport that [UrpcConnection] drives. One invocation of [run]
 * == one live socket: it connects, pumps frames from [outgoing] to the peer and decoded peer
 * frames into [incoming], and suspends until the connection closes (returns) or fails (throws).
 * It must NOT close [incoming]/[outgoing] — the manager owns their lifetime.
 *
 * The transport is unauthenticated: auth is per-call (carried in each [UrpcFrame.Open]'s
 * metadata by an interceptor), so there is no connect-time token.
 *
 * Abstracted so [UrpcConnection]'s multiplexing / reconnect / backpressure logic can be unit
 * tested with an in-memory fake, with no Ktor or server involved.
 */
interface UrpcConnectionTransport {
    /**
     * Runs one connection until it closes, calling [onOpen] once it is established. Throws
     * [UrpcConnectionRejectedException] when the server closes with a code in [URPC_REJECTED_CLOSE_CODES].
     */
    suspend fun run(
        outgoing: ReceiveChannel<UrpcFrame>,
        incoming: SendChannel<UrpcFrame>,
        onOpen: () -> Unit,
    )

    /**
     * Sends a plain request to the connection's address and returns its HTTP status, or null when
     * nothing answered. Browsers hide why a WebSocket failed to open; a plain request shows it.
     */
    suspend fun probe(): Int?
}

/** No reply to a heartbeat in time: the connection is treated as dead and replaced. */
class UrpcConnectionUnresponsiveException : RuntimeException("urpc connection stopped answering")

/**
 * Multiplexes every streaming and bidirectional urpc call over a single connection.
 *
 * Each call is a logical channel keyed by a per-connection [UrpcFrame.callId]; the connection is
 * opened lazily once there is ≥1 active call and reconnected with exponential backoff if it drops.
 * Server-streaming calls are re-`Open`ed on reconnect (an idempotent replay of the request);
 * bidirectional calls are fail-loud (no resume). One call's terminal `Error`/`Complete` ends only
 * that call — the shared socket stays up for the others.
 *
 * A server-streaming call that ends with a 401 is not failed at once: [tokenRefresher] runs (once
 * for every call that ended with a 401 while it ran) and the call is re-opened under a new call id
 * with fresh metadata. A second 401 before the call delivers any value fails the call.
 *
 * Auth and other per-call concerns live in [interceptors], which run when a call is opened. An
 * interceptor may **suspend** to gate a call (e.g. wait until authenticated): because a call is
 * only registered — and the socket only opened — once its interceptors complete, a gated call
 * makes no connection (so a logged-out client never opens a streaming socket). Interceptors
 * populate [UrpcCallContext.metadata], which is sent in the call's `Open` frame and re-resolved
 * on reconnect so a refreshed token is applied to re-opened calls.
 *
 * Unary calls do NOT go through here — they stay on plain HTTP in the owning factory (which runs
 * the same interceptor chain to populate request headers).
 */
internal class UrpcConnection(
    private val scope: CoroutineScope,
    private val transport: UrpcConnectionTransport,
    private val interceptors: List<UrpcClientInterceptor>,
    private val logger: UrpcLogger,
    private val connectionGate: Flow<Boolean>? = null,
    private val pingIntervalMs: Long = PING_INTERVAL_MS,
    private val tokenRefresher: suspend () -> Unit = {},
) {
    private val mutex = Mutex()
    private val refreshMutex = Mutex()
    private var refresh: Deferred<Unit>? = null
    private var nextCallId = 0L
    private val calls = mutableMapOf<Long, CallHandle>()
    private var lastConnectionHealthy = false
    private var reconnectDelayMs = INITIAL_RECONNECT_DELAY

    /**
     * The live connection's outgoing channel, or null while disconnected. A StateFlow (rather
     * than a plain var) so [sendClient] can *wait* for a connection instead of dropping frames:
     * a bidirectional call's request flow starts pumping as soon as the call registers, which on
     * a cold factory races the very first connect — frames sent in that window used to be
     * silently lost (the server saw the `Open` but never the `ClientData`, hanging the call).
     *
     * Mutated only under [mutex], and always set *after* the connection's `Open` replays are
     * enqueued, so an awakened sender can never enqueue `ClientData` ahead of its call's `Open`.
     */
    private val outgoingState = MutableStateFlow<SendChannel<UrpcFrame>?>(null)
    private var supervisorStarted = false

    /** Drives connect/disconnect: true while there is ≥1 active call. */
    private val activeCalls = MutableStateFlow(false)

    val status: StateFlow<UrpcConnectionStatus>
        field = MutableStateFlow<UrpcConnectionStatus>(UrpcConnectionStatus.Idle)

    private val reconnectRequests = Channel<Unit>(Channel.CONFLATED)
    private val pingRequests = Channel<Unit>(Channel.CONFLATED)

    /** Heartbeat calls awaiting their reply, by call id. Guarded by [mutex]. */
    private val pendingPings = mutableMapOf<Long, CompletableDeferred<Unit>>()

    /**
     * Stops the connection for good: open calls fail with [UrpcConnectionClosedException], and so
     * does every call opened afterwards.
     */
    fun close() {
        scope.launch(NonCancellable) { failAllCalls() }
        scope.cancel()
    }

    private suspend fun failAllCalls() {
        val open = mutex.withLock {
            calls.values.toList().also {
                calls.clear()
                activeCalls.value = false
            }
        }
        open.forEach { it.fail(UrpcConnectionClosedException()) }
    }

    fun reconnectNow() {
        reconnectRequests.trySend(Unit)
        pingRequests.trySend(Unit)
    }

    /** A streaming call: re-opened on reconnect (idempotent request replay). */
    fun <Req, Res> openStreaming(
        descriptor: StreamingServiceDescriptor<Req, Res>,
        request: Req,
    ): Flow<Res> = flow {
        val caller = LaunchContext.forLaunch(currentCoroutineContext())
        // Run interceptors before register to gate the call (e.g. wait until authenticated).
        buildMetadata(descriptor.name, UrpcCallKind.SERVER_STREAMING, caller)
        val payload =
            if (descriptor.isUnitRequest) null
            else serviceFunctionJson.encodeToJsonElement(descriptor.requestSerializer, request)
        val channel = Channel<Res>(CALL_BUFFER)
        val handle = register { id ->
            StreamingCallHandle(id, descriptor.name, UrpcCallKind.SERVER_STREAMING, caller, payload, descriptor.responseSerializer, channel)
        }
        try {
            for (value in channel) emit(value)
        } finally {
            unregister(handle)
            channel.cancel()
        }
    }

    /** A bidirectional call: requests stream as ClientData frames; fail-loud on disconnect. */
    fun <Req, Res> openBidirectional(
        descriptor: BidirectionalServiceDescriptor<Req, Res>,
        requests: Flow<Req>,
    ): Flow<Res> = flow {
        val caller = LaunchContext.forLaunch(currentCoroutineContext())
        // Run interceptors before register to gate the call (e.g. wait until authenticated).
        buildMetadata(descriptor.name, UrpcCallKind.BIDIRECTIONAL, caller)
        val channel = Channel<Res>(CALL_BUFFER)
        val handle = register { id ->
            BidiCallHandle(id, descriptor.name, UrpcCallKind.BIDIRECTIONAL, caller, descriptor.responseSerializer, channel)
        }
        val callId = handle.callId
        coroutineScope {
            val sender = launch {
                // Wait for the Open frame to be enqueued before pumping ClientData, so the
                // wire always sees Open before any request payload on this call.
                handle.opened.await()
                try {
                    requests.collect { req ->
                        sendClient(UrpcFrame.ClientData(callId, serviceFunctionJson.encodeToJsonElement(descriptor.requestSerializer, req)))
                    }
                    sendClient(UrpcFrame.ClientComplete(callId))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.warn("urpc: request flow failed for ${descriptor.name}: ${t.message}", t)
                }
            }
            try {
                for (value in channel) emit(value)
            } finally {
                sender.cancel()
                unregister(handle)
                channel.cancel()
            }
        }
    }

    /** Runs the interceptor chain (which may suspend to gate the call) and snapshots the metadata. */
    private suspend fun buildMetadata(wireName: String, kind: UrpcCallKind, caller: CoroutineContext): Map<String, String> {
        val context = UrpcCallContext(wireName, kind, callerContext = caller)
        interceptors.forEach { it.interceptOpen(context) }
        return context.metadata.toMap()
    }

    private suspend fun register(build: (Long) -> CallHandle): CallHandle {
        val (handle, out) = mutex.withLock {
            if (!scope.isActive) throw UrpcConnectionClosedException()
            if (!supervisorStarted) {
                supervisorStarted = true
                scope.launch { supervise() }
            }
            val id = ++nextCallId
            val handle = build(id)
            calls[id] = handle
            activeCalls.value = true
            handle to outgoingState.value
        }
        // Build metadata outside the lock: interceptors may suspend (e.g. bearer-token gating).
        // If a connection is already live, open immediately with fresh metadata; otherwise the
        // supervisor will connect (activeCalls just went true) and re-open every registered call.
        if (out != null) {
            val metadata = buildMetadata(handle.wireName, handle.callKind, handle.callerContext)
            out.trySend(handle.openFrame(metadata))
            handle.opened.complete(Unit)
        }
        return handle
    }

    private suspend fun unregister(handle: CallHandle) {
        mutex.withLock {
            // The handle's current id: a call re-opened after a 401 has moved to a new id.
            if (calls[handle.callId] === handle) {
                calls.remove(handle.callId)
                if (!handle.awaitingRefresh) outgoingState.value?.trySend(UrpcFrame.Cancel(handle.callId))
            }
            // Recompute unconditionally: the demux may already have removed this call on a
            // server Complete/Error, and the last removal must still drive teardown.
            activeCalls.value = calls.isNotEmpty()
        }
    }

    /** Removes a call and recomputes the connect/teardown signal; the handle is returned so
     *  terminal work (complete/fail) runs outside the lock. */
    private suspend fun removeCall(callId: Long): CallHandle? = mutex.withLock {
        calls.remove(callId)?.also { activeCalls.value = calls.isNotEmpty() }
    }

    private suspend fun sendClient(frame: UrpcFrame) {
        // Wait for a live connection rather than dropping the frame: a bidirectional sender can
        // race ahead of the factory's first connect, and anything sent in that window would be
        // lost for good (the call's `Open` replays on connect; its `ClientData` does not).
        // Sending OUTSIDE the mutex keeps real backpressure on the request flow without holding
        // the manager lock while suspended. If the connection dies instead, either this call is
        // failed as unresumable (bidirectional) or the send below fails on the closed channel.
        val out = outgoingState.filterNotNull().first()
        try {
            out.send(frame)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Socket dropped between the snapshot and the send — the call fails/re-opens via the manager.
            logger.debug("urpc: send dropped for call ${frame.callId}: ${t.message}")
        }
    }

    // --- connection supervisor ---

    @OptIn(FlowPreview::class)
    private suspend fun supervise() {
        // Linger-debounced active-calls signal: when the last call ends activeCalls goes false
        // immediately, but the socket lingers for LINGER_MS before tearing down. A new call
        // within the window sets activeCalls back to true (0ms debounce), cancelling the pending
        // false — the socket survives and the new call reuses it.
        val debouncedActive = activeCalls
            .debounce { if (it) 0L else LINGER_MS }
            .distinctUntilChanged()

        // Combine with the connection gate. The gate edge is NOT debounced by the linger
        // (the caller supplies its own grace period). Connect only when active && gateOpen.
        val demand = combine(debouncedActive, connectionGate ?: flowOf(true)) { active, gateOpen -> active to gateOpen }
            .distinctUntilChanged()

        demand.collectLatest { (active, gateOpen) ->
            when {
                !active -> status.value = UrpcConnectionStatus.Idle
                !gateOpen -> status.value = UrpcConnectionStatus.Paused
                else -> maintainConnection()
            }
        }
    }

    /** Keeps a connection open while calls need one, reporting each step in [status]. */
    private suspend fun maintainConnection() {
        var everOpened = false
        var failures = 0
        var lastFailure: Throwable? = null
        fun down() =
            if (everOpened) UrpcConnectionStatus.Reconnecting(failures, lastFailure)
            else UrpcConnectionStatus.Connecting(failures, lastFailure)

        status.value = down()
        reconnectDelayMs = INITIAL_RECONNECT_DELAY
        while (currentCoroutineContext().isActive) {
            var opened = false
            try {
                runConnection(onOpen = {
                    opened = true
                    everOpened = true
                    failures = 0
                    lastFailure = null
                    status.value = UrpcConnectionStatus.Connected
                })
                if (lastConnectionHealthy) reconnectDelayMs = INITIAL_RECONNECT_DELAY
            } catch (e: CancellationException) {
                throw e
            } catch (e: UrpcConnectionRejectedException) {
                awaitReconnectAfter(e)
                failures = 0
                lastFailure = null
                status.value = down()
                continue
            } catch (e: UrpcIdleDisconnectException) {
                // Server closed with 4008 (idle): not a failure — a present-but-idle
                // user's streams should resume promptly, so don't escalate backoff.
                reconnectDelayMs = INITIAL_RECONNECT_DELAY
            } catch (t: Throwable) {
                logger.warn("urpc connection error: ${t.message}", t)
                lastFailure = t
                if (!opened) failures++
            }
            if (!currentCoroutineContext().isActive) break
            if (!opened && failures >= PROBE_AFTER_FAILURES) {
                val rejection = probeForRejection()
                if (rejection != null) {
                    awaitReconnectAfter(rejection)
                    failures = 0
                    lastFailure = null
                    status.value = down()
                    continue
                }
            }
            status.value = down()
            val jitter = JITTER_MIN + Random.nextDouble() * (JITTER_MAX - JITTER_MIN)
            val skipped = withTimeoutOrNull((reconnectDelayMs * jitter).toLong()) { reconnectRequests.receive() } != null
            reconnectDelayMs = if (skipped) INITIAL_RECONNECT_DELAY else (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY)
        }
    }

    /** Reports [cause] as [UrpcConnectionStatus.Failed] and waits for [reconnectNow]. */
    private suspend fun awaitReconnectAfter(cause: UrpcConnectionRejectedException) {
        logger.warn("urpc connection refused: ${cause.message}", cause)
        status.value = UrpcConnectionStatus.Failed(cause)
        // A request made before the failure must not end it.
        reconnectRequests.tryReceive()
        reconnectRequests.receive()
        reconnectDelayMs = INITIAL_RECONNECT_DELAY
    }

    /**
     * A 4xx on the connection's address means something refuses it for good. 426 is the urpc
     * server's own answer, and 408 / 425 / 429 clear up by themselves.
     */
    private suspend fun probeForRejection(): UrpcConnectionRejectedException? {
        val statusCode = try {
            transport.probe()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            null
        } ?: return null
        val transient = statusCode == URPC_PROBE_STATUS || statusCode == 408 || statusCode == 425 || statusCode == 429
        return if (statusCode in 400..499 && !transient) UrpcConnectionRejectedException(statusCode = statusCode) else null
    }

    private suspend fun runConnection(onOpen: () -> Unit) {
        lastConnectionHealthy = false
        val outgoing = Channel<UrpcFrame>(Channel.BUFFERED)
        val incoming = Channel<UrpcFrame>(INCOMING_BUFFER)

        // Snapshot the active calls, then build metadata OUTSIDE the lock so a gating
        // interceptor (e.g. bearer-token waiting for login) never holds the mutex.
        // A call awaiting a token refresh is re-opened by the refresh, not here.
        val snapshot = mutex.withLock { calls.values.filterNot { it.awaitingRefresh } }
        val openFrames = snapshot.map { handle ->
            val metadata = buildMetadata(handle.wireName, handle.callKind, handle.callerContext)
            handle.openFrame(metadata)
        }
        // Re-acquire: enqueue the Opens, then publish outgoingState. A sender woken by this
        // state change must not get its ClientData onto the wire ahead of its call's Open.
        // Also open any calls that registered between the snapshot and now: they saw out==null
        // (old connection's finally cleared it) and didn't self-open, and the snapshot missed them.
        val missed = mutex.withLock {
            snapshot.zip(openFrames).forEach { (handle, frame) ->
                outgoing.trySend(frame)
                handle.opened.complete(Unit)
            }
            outgoingState.value = outgoing
            calls.values.filter { c -> !c.awaitingRefresh && snapshot.none { it === c } }
        }
        for (handle in missed) {
            val metadata = buildMetadata(handle.wireName, handle.callKind, handle.callerContext)
            outgoing.trySend(handle.openFrame(metadata))
            handle.opened.complete(Unit)
        }
        try {
            coroutineScope {
                val demux = launch { for (frame in incoming) handleServerFrame(frame) }
                val opened = CompletableDeferred<Unit>()
                val heartbeat = launch {
                    opened.await()
                    heartbeat(outgoing)
                }
                try {
                    transport.run(outgoing, incoming, onOpen = {
                        opened.complete(Unit)
                        onOpen()
                    })
                } finally {
                    demux.cancel()
                    heartbeat.cancel()
                }
            }
        } finally {
            mutex.withLock { pendingPings.clear() }
            // Clear the live-connection pointer and fail any call that can't survive a reconnect
            // (bidirectional). Reopenable (streaming) calls stay registered to be re-opened.
            val orphanedBidi = mutex.withLock {
                if (outgoingState.value === outgoing) outgoingState.value = null
                calls.values.filterNot { it.reopenable }.onEach { calls.remove(it.callId) }
            }
            orphanedBidi.forEach { it.fail(UrpcConnectionClosedException()) }
            if (orphanedBidi.isNotEmpty()) mutex.withLock { activeCalls.value = calls.isNotEmpty() }
            incoming.close()
            outgoing.close()
        }
    }

    /**
     * Pings every [pingIntervalMs], or at once on [reconnectNow], and fails the connection when a
     * ping goes unanswered for [PONG_TIMEOUT_MS]. A socket can look open long after it died (a laptop
     * waking from sleep, a changed network); browsers don't let a page send WebSocket pings itself.
     */
    private suspend fun heartbeat(outgoing: SendChannel<UrpcFrame>) {
        pingRequests.tryReceive()
        while (true) {
            withTimeoutOrNull(pingIntervalMs) { pingRequests.receive() }
            val pong = CompletableDeferred<Unit>()
            val callId = mutex.withLock { (++nextCallId).also { pendingPings[it] = pong } }
            outgoing.send(UrpcFrame.Open(callId, URPC_PING_WIRE_NAME))
            val answered = withTimeoutOrNull(PONG_TIMEOUT_MS) { pong.await() } != null
            mutex.withLock { pendingPings.remove(callId) }
            if (!answered) throw UrpcConnectionUnresponsiveException()
        }
    }

    private suspend fun handleServerFrame(frame: UrpcFrame) {
        val pong = mutex.withLock { pendingPings.remove(frame.callId) }
        if (pong != null) {
            pong.complete(Unit)
            return
        }
        when (frame) {
            is UrpcFrame.Data -> {
                lastConnectionHealthy = true
                val handle = mutex.withLock { calls[frame.callId]?.also { it.refreshedForAuth = false } }
                if (handle != null) {
                    try {
                        handle.deliver(frame.payload)
                    } catch (t: Throwable) {
                        // A consumer that cancels its flow cancels its per-call channel, and
                        // `send` on a cancelled channel throws CancellationException — so we must
                        // NOT blindly rethrow it, or one consumer's cancellation would silently
                        // kill this shared demux loop and stall every other call. Only propagate
                        // when our OWN coroutine is being cancelled (the socket is closing).
                        if (!currentCoroutineContext().isActive) throw t
                        logger.debug("urpc: dropped frame for call ${frame.callId}: ${t.message}")
                    }
                }
            }

            // Complete/Error removals recompute activeCalls just like unregister does: when the
            // LAST call ends via a server frame, the consumer's later unregister finds nothing to
            // remove — without the recompute here the manager would keep the socket alive forever.
            is UrpcFrame.Complete -> {
                lastConnectionHealthy = true
                removeCall(frame.callId)?.complete()
            }

            is UrpcFrame.Error -> {
                if (frame.statusCode == HTTP_UNAUTHORIZED && holdForRefresh(frame.callId)) return
                removeCall(frame.callId)?.fail(
                    ServiceException(
                        statusCode = frame.statusCode,
                        errorType = frame.error.type,
                        errorMessage = frame.error.message
                            ?: ErrorMessage(title = "Streaming Error", message = "An unknown error occurred"),
                    ),
                )
            }

            // Open / Cancel / ClientData / ClientComplete / Auth are client→server only.
            else -> logger.warn("urpc: ignoring unexpected server frame ${frame::class.simpleName}")
        }
    }

    /**
     * Keeps a streaming call that ended with a 401 registered and re-opens the call after a token
     * refresh. False when the call is not streaming or was already refreshed without delivering a
     * value since, so the caller fails the call.
     */
    private suspend fun holdForRefresh(callId: Long): Boolean {
        val handle = mutex.withLock {
            val handle = calls[callId]?.takeIf { it.reopenable && !it.refreshedForAuth } ?: return false
            handle.refreshedForAuth = true
            handle.awaitingRefresh = true
            handle
        }
        scope.launch {
            sharedRefresh()
            val metadata = buildMetadata(handle.wireName, handle.callKind, handle.callerContext)
            mutex.withLock {
                if (calls[handle.callId] !== handle) return@withLock
                calls.remove(handle.callId)
                handle.callId = ++nextCallId
                calls[handle.callId] = handle
                handle.awaitingRefresh = false
                // With no live connection, the next connection re-opens the call.
                outgoingState.value?.trySend(handle.openFrame(metadata))
            }
        }
        return true
    }

    /** Runs [tokenRefresher], or waits for the run already in progress. A failed refresh is ignored: the re-open's 401 fails the call. */
    private suspend fun sharedRefresh() {
        val running = refreshMutex.withLock {
            refresh?.takeIf { it.isActive } ?: scope.async { val _ = runCatching { tokenRefresher() } }.also { refresh = it }
        }
        running.await()
    }

    private interface CallHandle {
        var callId: Long
        val wireName: String
        val callKind: UrpcCallKind
        /** The launch context of the coroutine that made the call; every re-open passes it to the interceptors. */
        val callerContext: CoroutineContext
        val reopenable: Boolean
        /** Ended with a 401 and waits for [sharedRefresh] to re-open it. Guarded by [mutex]. */
        var awaitingRefresh: Boolean
        /** Re-opened after a 401 and has delivered no value since. Guarded by [mutex]. */
        var refreshedForAuth: Boolean
        /** Completed after this call's Open frame is enqueued on the outgoing channel, so a
         *  bidirectional sender can wait for the Open before pumping ClientData/ClientComplete. */
        val opened: CompletableDeferred<Unit>
        fun openFrame(metadata: Map<String, String>): UrpcFrame.Open
        suspend fun deliver(payload: JsonElement)
        fun complete()
        fun fail(error: Throwable)
    }

    private class StreamingCallHandle<Res>(
        override var callId: Long,
        override val wireName: String,
        override val callKind: UrpcCallKind,
        override val callerContext: CoroutineContext,
        private val payload: JsonElement?,
        private val serializer: KSerializer<Res>,
        private val output: SendChannel<Res>,
    ) : CallHandle {
        override val reopenable get() = true
        override var awaitingRefresh = false
        override var refreshedForAuth = false
        override val opened = CompletableDeferred<Unit>()
        override fun openFrame(metadata: Map<String, String>) = UrpcFrame.Open(callId, wireName, payload, metadata)
        override suspend fun deliver(payload: JsonElement) =
            output.send(serviceFunctionJson.decodeFromJsonElement(serializer, payload))
        override fun complete() { output.close() }
        override fun fail(error: Throwable) { output.close(error) }
    }

    private class BidiCallHandle<Res>(
        override var callId: Long,
        override val wireName: String,
        override val callKind: UrpcCallKind,
        override val callerContext: CoroutineContext,
        private val serializer: KSerializer<Res>,
        private val output: SendChannel<Res>,
    ) : CallHandle {
        override val reopenable get() = false
        override var awaitingRefresh = false
        override var refreshedForAuth = false
        override val opened = CompletableDeferred<Unit>()
        override fun openFrame(metadata: Map<String, String>) = UrpcFrame.Open(callId, wireName, payload = null, metadata = metadata)
        override suspend fun deliver(payload: JsonElement) =
            output.send(serviceFunctionJson.decodeFromJsonElement(serializer, payload))
        override fun complete() { output.close() }
        override fun fail(error: Throwable) { output.close(error) }
    }

    internal companion object {
        const val CALL_BUFFER = 64
        const val INCOMING_BUFFER = 64
        const val INITIAL_RECONNECT_DELAY = 1_000L
        const val MAX_RECONNECT_DELAY = 30_000L
        const val LINGER_MS = 5_000L
        const val PING_INTERVAL_MS = 20_000L
        const val PONG_TIMEOUT_MS = 10_000L
        const val PROBE_AFTER_FAILURES = 3
        const val JITTER_MIN = 0.5
        const val JITTER_MAX = 1.5
        const val HTTP_UNAUTHORIZED = 401
    }
}
