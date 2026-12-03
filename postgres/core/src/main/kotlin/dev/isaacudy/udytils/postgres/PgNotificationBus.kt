package dev.isaacudy.udytils.postgres

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.postgresql.PGConnection
import org.postgresql.jdbc.PgConnection
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridge from Postgres `LISTEN/NOTIFY` to Kotlin [SharedFlow]s.
 *
 * Holds a dedicated JDBC connection outside any pool (because a listener
 * connection must stay open forever and pool-returning it is meaningless). A
 * single background coroutine polls [PGConnection.getNotifications] on a
 * blocking thread and fans each notification out to the [SharedFlow]
 * registered for that channel.
 *
 * Usage:
 * ```
 * val flow: SharedFlow<String> = bus.listen("some_channel")
 * flow.filter { it == someKey }.collect { /* ... */ }
 * ```
 *
 * The listener reconnects automatically on connection failure. [awaitListening]
 * on a new channel wakes the listener with a `NOTIFY` on the bus's own wake
 * channel, so the `LISTEN` runs without waiting out the poll timeout.
 *
 * Channel names and payload semantics are entirely the caller's concern — this
 * class has no knowledge of them. The matching `pg_notify(channel, payload)`
 * triggers live in the consumer's migrations (see the `notifyTrigger` helper).
 *
 * Call [close] when the owning lifecycle (Ktor `Application`, test scope, etc.)
 * shuts down so the listener doesn't outlive its connection. The library does
 * not wire this for you — closing is the consumer's responsibility.
 */
class PgNotificationBus(
    private val jdbcUrl: String,
    private val username: String,
    private val password: String,
    private val extraBufferCapacity: Int = 128,
    private val reconnectDelayMs: Long = 2_000,
    private val pollTimeoutMs: Int = 500,
) : AutoCloseable {

    /** Convenience constructor for callers that already hold a [PostgresConfig]. */
    constructor(config: PostgresConfig) : this(config.jdbcUrl, config.username, config.password)

    private val logger = LoggerFactory.getLogger(PgNotificationBus::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flows = ConcurrentHashMap<String, MutableSharedFlow<String>>()
    private val listening = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val wakeChannel = "udytils_bus_wake_" + UUID.randomUUID().toString().replace("-", "")

    /** Set once the connection listens on [wakeChannel]; a wake sent earlier would be lost. */
    @Volatile
    private var connection: Connection? = null

    init {
        scope.launch {
            while (isActive) {
                try {
                    runConnection()
                } catch (cancel: CancellationException) {
                    // Don't swallow cancellation — let the loop exit so a
                    // stopped owner doesn't leave a phantom listener thrashing
                    // on a dead port.
                    throw cancel
                } catch (t: Throwable) {
                    // close() closes the connection under a blocked poll; that failure is the shutdown.
                    if (!isActive) break
                    logger.warn("Postgres notification listener failed, reconnecting in {}ms: {}", reconnectDelayMs, t.message)
                    delay(reconnectDelayMs)
                }
            }
        }
    }

    /**
     * Subscribe to notifications on [channel]. The returned [SharedFlow] is
     * process-wide; multiple callers subscribing to the same channel share one
     * flow. Payloads are the raw strings sent by `pg_notify(channel, payload)`.
     */
    fun listen(channel: String): SharedFlow<String> =
        flows.computeIfAbsent(channel) {
            MutableSharedFlow(replay = 0, extraBufferCapacity = extraBufferCapacity)
        }

    /**
     * Registers [channel] like [listen] and suspends until the listener connection has run
     * `LISTEN` for it. A notification sent before that is lost, so a caller that reads current
     * state and then follows changes awaits this first. The first call for a channel opens a
     * short-lived connection to wake the listener.
     */
    suspend fun awaitListening(channel: String) {
        listen(channel)
        val subscribed = listening.computeIfAbsent(channel) { CompletableDeferred() }
        if (!subscribed.isCompleted) wakeListener()
        subscribed.await()
    }

    // A failed wake leaves the LISTEN to the next poll cycle.
    private suspend fun wakeListener() {
        if (connection == null) return
        withContext(Dispatchers.IO) {
            runCatching {
                DriverManager.getConnection(jdbcUrl, username, password).use { wake ->
                    wake.createStatement().use { it.execute("NOTIFY \"$wakeChannel\"") }
                }
            }.onFailure { logger.debug("Could not wake the notification listener: {}", it.message) }
        }
    }

    /**
     * Cancels the listener coroutine and closes its JDBC connection, ending the
     * listener's database session before [close] returns. Safe to call multiple times.
     */
    override fun close() {
        scope.cancel()
        val _ = runCatching { connection?.close() }
    }

    private suspend fun runConnection() {
        DriverManager.getConnection(jdbcUrl, username, password).use { raw ->
            val conn = raw.unwrap(PgConnection::class.java)
            conn.createStatement().use { it.execute("LISTEN \"$wakeChannel\"") }
            connection = raw
            try {
                listenAndPoll(conn)
            } finally {
                connection = null
            }
        }
    }

    private suspend fun listenAndPoll(conn: PgConnection) {
        val subscribed = mutableSetOf<String>()

        // Subscribe to every channel that has a flow registered, plus any
        // added later (checked at the top of every poll iteration).
        while (scope.isActive) {
            val pending = flows.keys - subscribed
            for (ch in pending) {
                conn.createStatement().use { it.execute("LISTEN \"$ch\"") }
                subscribed += ch
                listening.computeIfAbsent(ch) { CompletableDeferred() }.complete(Unit)
                logger.debug("Listening to channel '{}'", ch)
            }

            val notifications = conn.getNotifications(pollTimeoutMs)
            notifications?.forEach { n ->
                flows[n.name]?.emit(n.parameter.orEmpty())
            }
        }
    }
}
