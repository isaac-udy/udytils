@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.isaacudy.udytils.urpc.client

import dev.isaacudy.udytils.urpc.BidirectionalServiceDescriptor
import dev.isaacudy.udytils.urpc.ServiceError
import dev.isaacudy.udytils.urpc.ServiceException
import dev.isaacudy.udytils.urpc.StreamingServiceDescriptor
import dev.isaacudy.udytils.urpc.UrpcClientInterceptor
import dev.isaacudy.udytils.urpc.URPC_PING_WIRE_NAME
import dev.isaacudy.udytils.urpc.UrpcConnectionRejectedException
import dev.isaacudy.udytils.urpc.UrpcConnectionStatus
import dev.isaacudy.udytils.urpc.UrpcFrame
import dev.isaacudy.udytils.urpc.UrpcLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Exercises [UrpcConnection]'s multiplexing core against an in-memory [FakeTransport] — no Ktor,
 * no server. Uses [UnconfinedTestDispatcher] so the connection's channel-handoff coroutines
 * (demux ↔ per-call flows) run eagerly. Delivered values are asserted by suspending on a
 * channel `receive()` (which lets `runTest` advance until delivery completes) rather than by
 * driving the scheduler by hand, which is brittle across the reconnect path.
 */
class UrpcConnectionTest {

    private fun strDesc(name: String) = StreamingServiceDescriptor(
        name = name,
        requestSerializer = String.serializer(),
        responseSerializer = String.serializer(),
        isUnitRequest = false,
    )

    private fun bidiDesc(name: String) = BidirectionalServiceDescriptor(
        name = name,
        requestSerializer = String.serializer(),
        responseSerializer = String.serializer(),
    )

    /** Captures what the manager sends, lets the test push server frames + simulate drops. */
    private class FakeTransport : UrpcConnectionTransport {
        val connections = Channel<Conn>(Channel.UNLIMITED)

        /** False makes each connection fail before it opens, like an unreachable server. */
        var opens = true

        /** What [probe] answers: an HTTP status, or null for no answer. */
        var probeStatus: Int? = null
        var probes = 0

        class Conn(
            val outgoing: ReceiveChannel<UrpcFrame>,
            val incoming: SendChannel<UrpcFrame>,
        ) {
            private val ended = CompletableDeferred<Throwable?>()
            suspend fun await(): Throwable? = ended.await()
            fun drop() { ended.complete(null) }
            fun dropWithIdleClose() { ended.complete(UrpcIdleDisconnectException()) }
            fun reject(closeCode: Short) { ended.complete(UrpcConnectionRejectedException(closeCode = closeCode)) }
        }

        override suspend fun run(outgoing: ReceiveChannel<UrpcFrame>, incoming: SendChannel<UrpcFrame>, onOpen: () -> Unit) {
            if (!opens) throw IllegalStateException("unreachable")
            onOpen()
            val conn = Conn(outgoing, incoming)
            connections.send(conn)
            val error = conn.await()
            if (error != null) throw error
        }

        override suspend fun probe(): Int? {
            probes++
            return probeStatus
        }
    }

    private fun ReceiveChannel<UrpcFrame>.drainOpens(): List<UrpcFrame.Open> =
        generateSequence { tryReceive().getOrNull() }.filterIsInstance<UrpcFrame.Open>().toList()

    private fun ReceiveChannel<UrpcFrame>.drain(): List<UrpcFrame> =
        generateSequence { tryReceive().getOrNull() }.toList()

    private fun newConnection(
        scope: CoroutineScope,
        transport: FakeTransport,
        interceptors: List<UrpcClientInterceptor> = emptyList(),
        connectionGate: Flow<Boolean>? = null,
        // Off unless a test is about the heartbeat, so other tests see only their own frames.
        pingIntervalMs: Long = Long.MAX_VALUE / 2,
        tokenRefresher: suspend () -> Unit = {},
    ) = UrpcConnection(
        scope = scope,
        transport = transport,
        interceptors = interceptors,
        logger = UrpcLogger.NoOp,
        connectionGate = connectionGate,
        pingIntervalMs = pingIntervalMs,
        tokenRefresher = tokenRefresher,
    )

    private fun unauthorized(callId: Long) =
        UrpcFrame.Error(callId, ServiceError(type = "UnauthorizedException", message = null), statusCode = 401)

    @Test
    fun closing_fails_open_calls_and_every_later_call() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val conn = newConnection(scope, transport)
        val open = async { runCatching { conn.openStreaming(strDesc("svc.a"), "r").collect { } } }
        transport.connections.receive()

        conn.close()

        assertIs<UrpcConnectionClosedException>(open.await().exceptionOrNull())
        val later = runCatching { conn.openStreaming(strDesc("svc.b"), "r").collect { } }
        assertIs<UrpcConnectionClosedException>(later.exceptionOrNull())
    }

    @Test
    fun status_follows_the_connection_through_a_drop() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        assertEquals(UrpcConnectionStatus.Idle, conn.status.value)

        val call = backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        val first = transport.connections.receive()
        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)

        transport.opens = false
        first.drop()
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 2)
        val reconnecting = assertIs<UrpcConnectionStatus.Reconnecting>(conn.status.value)
        assertTrue(reconnecting.attempt >= 2, "failed attempts are counted")
        assertTrue(reconnecting.lastFailure is IllegalStateException)

        transport.opens = true
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 2)
        transport.connections.receive()
        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)

        call.cancel()
        advanceTimeBy(UrpcConnection.LINGER_MS + 1)
        assertEquals(UrpcConnectionStatus.Idle, conn.status.value)
    }

    @Test
    fun status_is_connecting_until_the_first_connection_opens() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport().apply { opens = false }
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY)
        assertIs<UrpcConnectionStatus.Connecting>(conn.status.value)
    }

    @Test
    fun status_is_paused_while_the_gate_is_closed() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(false)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        assertEquals(UrpcConnectionStatus.Paused, conn.status.value)

        gate.value = true
        transport.connections.receive()
        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)
    }

    @Test
    fun a_rejecting_close_code_fails_until_reconnect_now() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        transport.connections.receive().reject(closeCode = 4403)
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 4)
        val failed = assertIs<UrpcConnectionStatus.Failed>(conn.status.value)
        assertEquals(4403.toShort(), failed.cause.closeCode)
        assertTrue(transport.connections.tryReceive().isFailure, "no retries while failed")

        conn.reconnectNow()
        transport.connections.receive()
        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)
    }

    @Test
    fun a_4xx_probe_after_repeated_failures_fails_the_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport().apply {
            opens = false
            probeStatus = 404
        }
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 4)
        val failed = assertIs<UrpcConnectionStatus.Failed>(conn.status.value)
        assertEquals(404, failed.cause.statusCode)
        assertEquals(1, transport.probes)
    }

    @Test
    fun the_servers_own_probe_answer_keeps_retrying() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport().apply {
            opens = false
            probeStatus = 426
        }
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 4)
        assertIs<UrpcConnectionStatus.Connecting>(conn.status.value)
        assertTrue(transport.probes >= 1)
    }

    @Test
    fun reconnect_now_skips_the_backoff() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport().apply { opens = false }
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceTimeBy(UrpcConnection.MAX_RECONNECT_DELAY * 2)
        transport.opens = true
        conn.reconnectNow()
        transport.connections.receive()
        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)
    }

    @Test
    fun an_unanswered_ping_replaces_the_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport, pingIntervalMs = 1_000)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        val first = transport.connections.receive()
        first.outgoing.drain()

        advanceTimeBy(1_000 + UrpcConnection.PONG_TIMEOUT_MS + 1)
        assertTrue(transport.connections.receive() !== first, "a dead connection is replaced")
    }

    @Test
    fun a_ping_answered_by_complete_or_error_keeps_the_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport, pingIntervalMs = 1_000)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        val c = transport.connections.receive()
        c.outgoing.drain()

        advanceTimeBy(1_001)
        val firstPing = c.outgoing.drainOpens().single { it.wireName == URPC_PING_WIRE_NAME }
        c.incoming.send(UrpcFrame.Complete(firstPing.callId))
        advanceTimeBy(1_001)
        // A server older than the heartbeat answers the unknown call with an error.
        val secondPing = c.outgoing.drainOpens().single { it.wireName == URPC_PING_WIRE_NAME }
        c.incoming.send(UrpcFrame.Error(secondPing.callId, ServiceError(type = "NotFound", message = null), statusCode = 404))
        advanceTimeBy(UrpcConnection.PONG_TIMEOUT_MS)

        assertEquals(UrpcConnectionStatus.Connected, conn.status.value)
        assertTrue(transport.connections.tryReceive().isFailure)
    }

    @Test
    fun demultiplexes_concurrent_calls_by_callId() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val a = Channel<String>(Channel.UNLIMITED)
        val b = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "ra").collect { a.send(it) } }
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "rb").collect { b.send(it) } }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val opens = c.outgoing.drainOpens()
        val idA = opens.first { it.wireName == "svc.a" }.callId
        val idB = opens.first { it.wireName == "svc.b" }.callId

        c.incoming.send(UrpcFrame.Data(idA, JsonPrimitive("a1")))
        c.incoming.send(UrpcFrame.Data(idB, JsonPrimitive("b1")))
        c.incoming.send(UrpcFrame.Data(idA, JsonPrimitive("a2")))

        assertEquals("a1", a.receive())
        assertEquals("a2", a.receive())
        assertEquals("b1", b.receive())
        // One shared connection served both calls.
        assertTrue(transport.connections.tryReceive().isFailure)
    }

    @Test
    fun complete_ends_only_that_call() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val aDone = CompletableDeferred<Unit>()
        val b = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { }; aDone.complete(Unit) }
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "r").collect { b.send(it) } }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val opens = c.outgoing.drainOpens()
        val idA = opens.first { it.wireName == "svc.a" }.callId
        val idB = opens.first { it.wireName == "svc.b" }.callId

        c.incoming.send(UrpcFrame.Complete(idA))
        c.incoming.send(UrpcFrame.Data(idB, JsonPrimitive("b1")))

        aDone.await() // svc.a completed
        assertEquals("b1", b.receive()) // svc.b unaffected
    }

    @Test
    fun error_fails_only_that_call_and_keeps_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val aError = CompletableDeferred<Throwable>()
        val b = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch {
            try {
                conn.openStreaming(strDesc("svc.a"), "r").collect { }
            } catch (t: Throwable) {
                aError.complete(t)
            }
        }
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "r").collect { b.send(it) } }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val opens = c.outgoing.drainOpens()
        val idA = opens.first { it.wireName == "svc.a" }.callId
        val idB = opens.first { it.wireName == "svc.b" }.callId

        c.incoming.send(UrpcFrame.Error(idA, ServiceError(type = "Boom", message = null), statusCode = 418))
        c.incoming.send(UrpcFrame.Data(idB, JsonPrimitive("ok")))

        val error = aError.await()
        assertTrue(error is ServiceException, "expected ServiceException, got $error")
        assertEquals(418, error.statusCode)
        assertEquals("ok", b.receive()) // svc.b unaffected
        // The shared connection survived one call's error.
        assertTrue(transport.connections.tryReceive().isFailure)
    }

    @Test
    fun cancelling_collector_sends_cancel_frame() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val job = backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val open = c.outgoing.drainOpens().single()

        job.cancel()
        advanceUntilIdle()

        val cancels = c.outgoing.drain().filterIsInstance<UrpcFrame.Cancel>()
        assertTrue(cancels.any { it.callId == open.callId }, "expected a Cancel for call ${open.callId}")
    }

    @Test
    fun reconnect_reopens_active_streaming_call() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val received = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { received.send(it) } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val open1 = c1.outgoing.drainOpens().single()
        c1.drop() // socket dropped without a Complete
        advanceUntilIdle() // backoff delay elapses under virtual time

        val c2 = transport.connections.receive()
        val open2 = c2.outgoing.drainOpens().single()
        assertEquals(open1.wireName, open2.wireName)
        assertEquals(open1.callId, open2.callId) // same logical call, re-opened

        c2.incoming.send(UrpcFrame.Data(open2.callId, JsonPrimitive("after-reconnect")))
        assertEquals("after-reconnect", received.receive())
    }

    @Test
    fun suspending_interceptor_gates_the_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = CompletableDeferred<Unit>()
        // Interceptor suspends until "logged in" — gating the call before it registers.
        val conn = newConnection(backgroundScope, transport, listOf(UrpcClientInterceptor { gate.await() }))
        val received = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { received.send(it) } }
        advanceUntilIdle()

        // Interceptor is still suspended → call never registered → no socket opened.
        assertTrue(
            transport.connections.tryReceive().isFailure,
            "no connection should open while the interceptor gates the call",
        )

        gate.complete(Unit) // "log in"
        advanceUntilIdle()

        val c = transport.connections.receive()
        val open = c.outgoing.drainOpens().single()
        c.incoming.send(UrpcFrame.Data(open.callId, JsonPrimitive("hi")))
        assertEquals("hi", received.receive())
    }

    @Test
    fun bidirectional_requests_sent_before_first_connect_are_not_dropped() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        // The manager's supervisor runs on a QUEUED dispatcher while the collector (and therefore
        // the bidirectional request sender) runs unconfined — so the sender pumps its requests
        // before the first connection exists. This is the cold-factory race that used to drop
        // every pre-connect ClientData frame (the server saw the Open but no data — a hung call).
        val connectionScope = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        val conn = newConnection(connectionScope, transport)

        backgroundScope.launch {
            conn.openBidirectional(
                bidiDesc("svc.echo"),
                flow {
                    emit("a")
                    emit("b")
                    emit("c")
                    awaitCancellation() // consumer-driven call: keep the request side open
                },
            ).collect { }
        }
        advanceUntilIdle() // now let the supervisor connect

        val c = transport.connections.receive()
        val frames = c.outgoing.drain()
        assertTrue(frames.first() is UrpcFrame.Open, "Open must reach the wire first, got $frames")
        assertEquals(
            listOf("a", "b", "c"),
            frames.filterIsInstance<UrpcFrame.ClientData>().map { (it.payload as JsonPrimitive).content },
            "requests sent before the first connect must be delivered once it is up",
        )
    }

    @Test
    fun last_call_completing_via_server_frame_tears_down_the_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val done = CompletableDeferred<Unit>()
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { }; done.complete(Unit) }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val open = c.outgoing.drainOpens().single()
        c.incoming.send(UrpcFrame.Complete(open.callId))
        done.await()
        // Advance past the linger window (debounce delays the false→teardown signal)
        testScheduler.advanceTimeBy(UrpcConnection.LINGER_MS + 1000)
        advanceUntilIdle()

        // After the linger window, the connection tears down.
        c.outgoing.drain()
        assertTrue(c.outgoing.isClosedForReceive, "manager should close the connection once no calls remain")
        assertTrue(transport.connections.tryReceive().isFailure, "no reconnect should follow teardown")
    }

    @Test
    fun interceptor_metadata_is_sent_in_open_frame() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(
            backgroundScope,
            transport,
            listOf(UrpcClientInterceptor { it.metadata["authorization"] = "Bearer xyz" }),
        )
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val open = c.outgoing.drainOpens().single()
        assertEquals("Bearer xyz", open.metadata["authorization"])
    }

    @Test
    fun linger_keeps_connection_alive_for_a_new_call() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        val aDone = CompletableDeferred<Unit>()
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { }; aDone.complete(Unit) }
        advanceUntilIdle()

        val c = transport.connections.receive()
        val openA = c.outgoing.drainOpens().single()

        c.incoming.send(UrpcFrame.Complete(openA.callId))
        aDone.await()

        // Open call B during the linger window (before LINGER_MS elapses)
        val b = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "r").collect { b.send(it) } }
        advanceUntilIdle()

        assertTrue(transport.connections.tryReceive().isFailure, "should reuse the lingered connection")
        val openB = c.outgoing.drainOpens().first { it.wireName == "svc.b" }
        c.incoming.send(UrpcFrame.Data(openB.callId, JsonPrimitive("via-linger")))
        assertEquals("via-linger", b.receive())
    }

    @Test
    fun reconnect_uses_fresh_interceptor_metadata() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        var token = "token-1"
        val conn = newConnection(
            backgroundScope, transport,
            listOf(UrpcClientInterceptor { it.metadata["authorization"] = "Bearer $token" }),
        )
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val open1 = c1.outgoing.drainOpens().single()
        assertEquals("Bearer token-1", open1.metadata["authorization"])

        token = "token-2"
        c1.drop()
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        val open2 = c2.outgoing.drainOpens().single()
        assertEquals(
            "Bearer token-2", open2.metadata["authorization"],
            "reconnect should re-run interceptors to pick up the refreshed token",
        )
    }

    @Test
    fun a_stream_ending_with_401_is_reopened_under_a_new_id_with_the_refreshed_token() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        var token = "expired"
        var refreshes = 0
        val conn = newConnection(
            backgroundScope, transport,
            listOf(UrpcClientInterceptor { it.metadata["authorization"] = "Bearer $token" }),
            tokenRefresher = { refreshes++; token = "fresh" },
        )
        val values = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { values.send(it) } }
        advanceUntilIdle()
        val c = transport.connections.receive()
        val first = c.outgoing.drainOpens().single()

        c.incoming.send(unauthorized(first.callId))
        advanceUntilIdle()

        val reopened = c.outgoing.drainOpens().single()
        assertEquals(1, refreshes)
        assertEquals("Bearer fresh", reopened.metadata["authorization"])
        assertTrue(reopened.callId != first.callId, "the re-open uses a new call id")
        assertEquals(first.payload, reopened.payload)
        c.incoming.send(UrpcFrame.Data(reopened.callId, JsonPrimitive("ok")))
        assertEquals("ok", values.receive())
        assertTrue(transport.connections.tryReceive().isFailure, "the shared connection stays up")
    }

    @Test
    fun streams_ending_with_401_together_share_one_refresh() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val refreshed = CompletableDeferred<Unit>()
        var refreshes = 0
        val conn = newConnection(backgroundScope, transport, tokenRefresher = { refreshes++; refreshed.await() })
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "r").collect { } }
        advanceUntilIdle()
        val c = transport.connections.receive()
        val opens = c.outgoing.drainOpens()

        opens.forEach { c.incoming.send(unauthorized(it.callId)) }
        advanceUntilIdle()
        assertEquals(emptyList(), c.outgoing.drainOpens(), "no call re-opens before the refresh ends")
        refreshed.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, refreshes)
        assertEquals(setOf("svc.a", "svc.b"), c.outgoing.drainOpens().map { it.wireName }.toSet())
    }

    @Test
    fun a_second_401_before_any_value_fails_the_stream() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        var refreshes = 0
        val conn = newConnection(backgroundScope, transport, tokenRefresher = { refreshes++ })
        val failure = CompletableDeferred<Throwable?>()
        backgroundScope.launch { failure.complete(runCatching { conn.openStreaming(strDesc("svc.a"), "r").collect { } }.exceptionOrNull()) }
        advanceUntilIdle()
        val c = transport.connections.receive()
        c.incoming.send(unauthorized(c.outgoing.drainOpens().single().callId))
        advanceUntilIdle()

        c.incoming.send(unauthorized(c.outgoing.drainOpens().single().callId))

        val error = failure.await()
        assertIs<ServiceException>(error)
        assertEquals(401, error.statusCode)
        assertEquals(1, refreshes)
    }

    @Test
    fun a_401_after_the_stream_delivered_a_value_refreshes_again() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        var refreshes = 0
        val conn = newConnection(backgroundScope, transport, tokenRefresher = { refreshes++ })
        val values = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { values.send(it) } }
        advanceUntilIdle()
        val c = transport.connections.receive()
        c.incoming.send(unauthorized(c.outgoing.drainOpens().single().callId))
        advanceUntilIdle()
        val second = c.outgoing.drainOpens().single()
        c.incoming.send(UrpcFrame.Data(second.callId, JsonPrimitive("one")))
        assertEquals("one", values.receive())

        c.incoming.send(unauthorized(second.callId))
        advanceUntilIdle()

        val third = c.outgoing.drainOpens().single()
        assertEquals(2, refreshes)
        c.incoming.send(UrpcFrame.Data(third.callId, JsonPrimitive("two")))
        assertEquals("two", values.receive())
    }

    @Test
    fun a_stream_whose_connection_drops_during_the_refresh_reopens_on_the_next_connection() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val refreshed = CompletableDeferred<Unit>()
        val conn = newConnection(backgroundScope, transport, tokenRefresher = { refreshed.await() })
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        val c1 = transport.connections.receive()
        c1.incoming.send(unauthorized(c1.outgoing.drainOpens().single().callId))
        advanceUntilIdle()

        c1.drop()
        advanceUntilIdle()
        val c2 = transport.connections.receive()
        assertEquals(emptyList(), c2.outgoing.drainOpens(), "the new connection leaves the call to the refresh")
        refreshed.complete(Unit)

        assertEquals("svc.a", assertIs<UrpcFrame.Open>(c2.outgoing.receive()).wireName)
    }

    @Test
    fun a_bidirectional_call_ending_with_401_fails_without_a_refresh() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        var refreshes = 0
        val conn = newConnection(backgroundScope, transport, tokenRefresher = { refreshes++ })
        val failure = CompletableDeferred<Throwable?>()
        backgroundScope.launch {
            failure.complete(runCatching { conn.openBidirectional(bidiDesc("svc.chat"), flow { awaitCancellation() }).collect { } }.exceptionOrNull())
        }
        advanceUntilIdle()
        val c = transport.connections.receive()

        c.incoming.send(unauthorized(c.outgoing.drainOpens().single().callId))

        assertEquals(401, (failure.await() as ServiceException).statusCode)
        assertEquals(0, refreshes)
    }

    @Test
    fun logout_during_reconnect_does_not_wedge_the_manager() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        // Mutable gate: starts open (logged in), can be closed (logout).
        var gating = false
        val gate = CompletableDeferred<Unit>()
        val conn = newConnection(backgroundScope, transport, listOf(UrpcClientInterceptor {
            if (gating) gate.await() // hangs forever when "logged out"
            it.metadata["authorization"] = "Bearer token"
        }))

        val job = backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val _ = c1.outgoing.drainOpens().single()

        // "Log out": close the gate, then drop the connection. The reconnect path runs
        // buildMetadata which now hangs. If buildMetadata were under the mutex, cancelling
        // the collector (which calls unregister → needs the mutex) would deadlock.
        gating = true
        c1.drop()
        advanceUntilIdle()

        // Cancel the collector — simulates logout tearing down the streaming call's flow.
        // This calls unregister, which acquires the mutex. If the manager were wedged
        // (mutex held by the gating buildMetadata), this would hang and the test would time out.
        job.cancel()
        advanceUntilIdle()

        // The job completed: unregister succeeded, no deadlock.
        assertTrue(job.isCancelled, "collector should have been cancelled cleanly")
    }

    @Test
    fun call_registered_during_reconnect_metadata_phase_is_opened() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        // Interceptor that can be made controllably slow to hold the reconnect in its
        // metadata-building phase (outside the mutex, between snapshot and publish).
        val interceptorGate = CompletableDeferred<Unit>()
        var slowInterceptor = false
        val conn = newConnection(backgroundScope, transport, listOf(UrpcClientInterceptor {
            if (slowInterceptor) interceptorGate.await()
        }))

        val a = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { a.send(it) } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val _ = c1.outgoing.drainOpens().single()

        // Make the interceptor slow, then drop — the reconnect will hang in buildMetadata.
        slowInterceptor = true
        c1.drop()
        advanceUntilIdle()

        // While the reconnect is stuck building metadata (outside the mutex), register a new
        // call. It sees out==null (old connection's finally cleared it) and doesn't self-open.
        // Without the missed-call fix, this call would sit registered-but-unopened.
        val b = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.b"), "r").collect { b.send(it) } }
        advanceUntilIdle()

        // Release the interceptor — reconnect finishes and publishes the new connection.
        slowInterceptor = false
        interceptorGate.complete(Unit)
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        val opens = c2.outgoing.drainOpens()
        assertTrue(
            opens.any { it.wireName == "svc.b" },
            "call registered during the metadata phase must be opened on the new connection, got: ${opens.map { it.wireName }}",
        )

        // Verify svc.b actually works on this connection.
        val openB = opens.first { it.wireName == "svc.b" }
        c2.incoming.send(UrpcFrame.Data(openB.callId, JsonPrimitive("hello-b")))
        assertEquals("hello-b", b.receive())
    }

    @Test
    fun bidi_registered_during_reconnect_metadata_phase_sends_open_before_client_data() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val interceptorGate = CompletableDeferred<Unit>()
        var slowInterceptor = false
        val conn = newConnection(backgroundScope, transport, listOf(UrpcClientInterceptor {
            if (slowInterceptor) interceptorGate.await()
        }))

        // Establish a streaming call so the connection exists.
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()
        val c1 = transport.connections.receive()
        c1.outgoing.drain()

        // Make the interceptor slow, drop the connection — reconnect hangs in metadata phase.
        slowInterceptor = true
        c1.drop()
        advanceUntilIdle()

        // While reconnect is stuck, register a bidi call that immediately pumps requests.
        // Catch UrpcConnectionClosedException: bidi calls are not reopenable, so the test-scope
        // teardown fails the call via runConnection's finally block.
        backgroundScope.launch {
            try {
                conn.openBidirectional(
                    bidiDesc("svc.echo"),
                    flow {
                        emit("x")
                        emit("y")
                        awaitCancellation()
                    },
                ).collect { }
            } catch (_: UrpcConnectionClosedException) { }
        }
        advanceUntilIdle()

        // Release the interceptor — reconnect publishes the connection, missed-path opens
        // the bidi call, and the bidi sender's opened-latch fires.
        slowInterceptor = false
        interceptorGate.complete(Unit)
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        val frames = c2.outgoing.drain()

        // The bidi call's Open must appear before any of its ClientData on the wire.
        val bidiOpen = frames.indexOfFirst { it is UrpcFrame.Open && it.wireName == "svc.echo" }
        val firstBidiData = frames.indexOfFirst { it is UrpcFrame.ClientData }
        assertTrue(bidiOpen >= 0, "bidi Open must be on the wire, got: ${frames.map { it::class.simpleName }}")
        assertTrue(firstBidiData >= 0, "bidi ClientData must be on the wire")
        assertTrue(
            bidiOpen < firstBidiData,
            "Open (index $bidiOpen) must precede ClientData (index $firstBidiData) on the wire",
        )
    }

    @Test
    fun unhealthy_connection_does_not_reset_backoff() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        c1.outgoing.drain()
        val t0 = testScheduler.currentTime
        c1.drop()
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        c2.outgoing.drain()
        val delay1 = testScheduler.currentTime - t0

        val t1 = testScheduler.currentTime
        c2.drop()
        advanceUntilIdle()

        val c3 = transport.connections.receive()
        c3.outgoing.drain()
        val delay2 = testScheduler.currentTime - t1

        // Jitter applies a random factor in [0.5, 1.5] to the base delay,
        // so we check bounds rather than exact values.
        val baseDelay1 = UrpcConnection.INITIAL_RECONNECT_DELAY
        val baseDelay2 = UrpcConnection.INITIAL_RECONNECT_DELAY * 2
        assertTrue(
            delay1 >= (baseDelay1 * UrpcConnection.JITTER_MIN).toLong() &&
                delay1 <= (baseDelay1 * UrpcConnection.JITTER_MAX).toLong(),
            "first delay $delay1 should be within jitter bounds of $baseDelay1",
        )
        assertTrue(
            delay2 >= (baseDelay2 * UrpcConnection.JITTER_MIN).toLong() &&
                delay2 <= (baseDelay2 * UrpcConnection.JITTER_MAX).toLong(),
            "second delay $delay2 should be within jitter bounds of $baseDelay2",
        )
        assertTrue(delay2 > delay1 / 2, "backoff should generally increase: $delay1 -> $delay2")
    }

    @Test
    fun idle_disconnect_resets_backoff() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val conn = newConnection(backgroundScope, transport)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        // First connection drops unhealthily to escalate backoff.
        val c1 = transport.connections.receive()
        c1.outgoing.drain()
        c1.drop()
        advanceUntilIdle()

        // Second connection drops unhealthily — backoff should be 2x now.
        val c2 = transport.connections.receive()
        c2.outgoing.drain()
        c2.drop()
        advanceUntilIdle()

        // Third connection: server closes with idle (UrpcIdleDisconnectException).
        val c3 = transport.connections.receive()
        c3.outgoing.drain()
        val t3 = testScheduler.currentTime
        c3.dropWithIdleClose()
        advanceUntilIdle()

        // The reconnect after idle close should use INITIAL delay (reset),
        // not the escalated backoff.
        val c4 = transport.connections.receive()
        c4.outgoing.drain()
        val delay3 = testScheduler.currentTime - t3
        val baseDelay = UrpcConnection.INITIAL_RECONNECT_DELAY
        assertTrue(
            delay3 <= (baseDelay * UrpcConnection.JITTER_MAX).toLong(),
            "delay after idle close ($delay3) should use initial backoff ($baseDelay), not escalated",
        )
    }

    // --- connection gate tests ---

    @Test
    fun gate_closed_tears_down_connection_and_keeps_calls_registered() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(true)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        val received = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { received.send(it) } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val open1 = c1.outgoing.drainOpens().single()
        c1.incoming.send(UrpcFrame.Data(open1.callId, JsonPrimitive("before-gate")))
        assertEquals("before-gate", received.receive())

        // Close the gate — connection should tear down.
        gate.value = false
        advanceUntilIdle()

        // The connection's outgoing channel should be closed (torn down).
        c1.outgoing.drain()
        assertTrue(c1.outgoing.isClosedForReceive, "connection should tear down when gate closes")

        // No new connection while gate is closed.
        assertTrue(transport.connections.tryReceive().isFailure, "no connection while gate is closed")
    }

    @Test
    fun gate_reopen_reconnects_and_replays_opens() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(true)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        val received = Channel<String>(Channel.UNLIMITED)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { received.send(it) } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        val _ = c1.outgoing.drainOpens().single()

        // Close then reopen the gate.
        gate.value = false
        advanceUntilIdle()
        c1.outgoing.drain()

        gate.value = true
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        val open2 = c2.outgoing.drainOpens().single()
        assertEquals("svc.a", open2.wireName, "call should be re-opened on gate reopen")

        // Verify the call still works.
        c2.incoming.send(UrpcFrame.Data(open2.callId, JsonPrimitive("after-gate")))
        assertEquals("after-gate", received.receive())
    }

    @Test
    fun consumer_flows_never_error_across_gate_cycle() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(true)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        val received = Channel<String>(Channel.UNLIMITED)
        val errors = Channel<Throwable>(Channel.UNLIMITED)
        backgroundScope.launch {
            try {
                conn.openStreaming(strDesc("svc.a"), "r").collect { received.send(it) }
            } catch (t: Throwable) {
                errors.send(t)
            }
        }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        c1.outgoing.drainOpens()

        // Gate cycle: close then reopen.
        gate.value = false
        advanceUntilIdle()
        c1.outgoing.drain()
        gate.value = true
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        val open2 = c2.outgoing.drainOpens().single()
        c2.incoming.send(UrpcFrame.Data(open2.callId, JsonPrimitive("survived")))
        assertEquals("survived", received.receive())

        // No errors should have been reported.
        assertTrue(errors.tryReceive().isFailure, "streaming call should not error on gate cycle")
    }

    @Test
    fun gate_cycle_does_not_escalate_backoff() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(true)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        val c1 = transport.connections.receive()
        c1.outgoing.drain()

        // Close the gate (deliberate teardown, not a failure).
        gate.value = false
        advanceUntilIdle()
        c1.outgoing.drain()

        // Reopen — should reconnect with initial delay, not escalated.
        val t0 = testScheduler.currentTime
        gate.value = true
        advanceUntilIdle()

        val c2 = transport.connections.receive()
        c2.outgoing.drain()
        val reconnectDelay = testScheduler.currentTime - t0

        // The reconnect should be near-instant (no backoff from the gate cycle).
        assertTrue(
            reconnectDelay <= 100,
            "reconnect after gate reopen should not have backoff delay ($reconnectDelay ms)",
        )
    }

    @Test
    fun gate_closed_prevents_connection_even_with_active_calls() = runTest(UnconfinedTestDispatcher()) {
        val transport = FakeTransport()
        val gate = MutableStateFlow(false)
        val conn = newConnection(backgroundScope, transport, connectionGate = gate)
        backgroundScope.launch { conn.openStreaming(strDesc("svc.a"), "r").collect { } }
        advanceUntilIdle()

        // Gate is closed from the start — no connection should be opened.
        assertTrue(transport.connections.tryReceive().isFailure, "no connection when gate starts closed")

        // Open the gate — connection should now be established.
        gate.value = true
        advanceUntilIdle()

        val c = transport.connections.receive()
        val opens = c.outgoing.drainOpens()
        assertTrue(opens.any { it.wireName == "svc.a" }, "call should be opened when gate opens")
    }
}
