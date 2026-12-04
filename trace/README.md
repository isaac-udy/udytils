# Trace

Compile-time tracing for Kotlin Multiplatform. A Kotlin IR compiler plugin wraps each eligible
function body in span probes. The runtime records a span for a call only when a registered sink
selects the call's site; every other probe checks one flag and returns. Sinks turn spans into
analytics events, timings, or OpenTelemetry traces, so the code being measured contains no
measurement calls.

> **Beta.** The trace artifacts are not in a release yet. The API and the span model can change
> between versions.

## Design

- **Probe every function, select sites at run time.** The compiler plugin instruments every
  eligible function in the configured packages. Rules and sinks choose sites when the application
  runs, so changing an analytics event or a metric changes only the rules module, never the
  feature code.
- **Rules reference code by function reference, not by name.** `onCalled(Greet::invoke)` names a
  declaration that the compiler checks. Renaming `Greet.invoke` fails the rules module's compile
  in place of silently dropping an event.
- **Typed events and a hand-written vendor mapping.** Rules build values of the application's own
  sealed types. The library sends no event to a vendor; a sink that the application writes maps each
  event to a vendor name, so renaming a Kotlin class never renames a vendor event or a dashboard
  metric.
- **A user action starts its own trace.** A ViewModel call starts a new trace that links to the
  screen's visit span, and is not a child of that visit span. A visit span can stay open for the
  life of the screen and is lost when the process dies; the action traces do not depend on the
  visit span ending.
- **A compiler plugin, not KSP.** A KSP decorator wraps only `fun interface` boundaries. The IR
  plugin also covers class methods such as ViewModel functions, and passes the current span into
  `launch` and other coroutine builders.

## Modules

| Artifact | Platforms | What it is |
|---|---|---|
| `trace-runtime` | JVM, Android, iOS, wasmJs, js | Spans, sinks, propagation across coroutines and Flows, the analytics and metric rule DSL |
| `trace-compiler-plugin` | Kotlin compiler | Inserts the probes and rewrites the `onCalled`, `onConstructed` and `declarationIdOf` references |
| `trace-gradle-plugin` | Gradle | Three plugins: `dev.isaacudy.udytils.trace`, `dev.isaacudy.udytils.trace-site-table`, `dev.isaacudy.udytils.trace-viewer` |
| `trace-otlp` | JVM, Android, iOS, wasmJs, js | `OtlpSpanExporter`: a sink that posts spans to an OpenTelemetry collector as OTLP/HTTP JSON |
| `trace-enro` | JVM, Android, iOS, wasmJs, js | `TraceNavigationPlugin`: a visit span for each [Enro](https://github.com/isaac-udy/Enro) destination, and the `onScreen` selector |

## Model

- A **site** (`TraceSite`) is one instrumented function body. The compiler plugin creates one
  site per body as a static field. `TraceSite.declarationId` names the declaration that rules
  reference: for an override or a `fun interface` lambda, the overridden interface method.
- A **sink** (`SpanSink`) states which sites it requires, with `SiteFlags`, and receives the
  spans of those sites. `Trace.addSink` registers a sink and recomputes the flags of every site.
  A site that no sink selects records nothing.
- A **span** (`Span`) records one call, collection, construction or visit: its trace ID, span ID,
  parent, duration and `Outcome` (`Returned`, `Threw`, `Cancelled`). `SpanKind` distinguishes the
  five kinds:

  | Kind | Records |
  |---|---|
  | `Call` | One call of the site's function |
  | `Collect` | One collection of the `Flow` that the site's function returns |
  | `FirstValue` | The time from the start of a collection to the collection's first value |
  | `Construction` | One run of a class's property initializers and `init` blocks |
  | `Visit` | One visit of a lifecycle that no function call covers, such as a screen, from `Trace.startVisit` to `Trace.endVisit` |

- **Propagation.** The current span is a thread-local on JVM, Android and iOS, and a global on
  wasmJs and js, which run one thread. Suspend functions hand the current span to their callees across
  suspension points. The plugin adds the current span as a `TraceContext` element to the context
  of `launch`, `async`, `withContext` and `flowOn`. A `Flow` that an instrumented function returns
  runs its upstream under the collection's span.
- **Links.** A span that starts a new trace links to the spans that `Trace.linkRoots` resolvers
  return for the call's receiver. `TraceNavigationPlugin` registers a resolver that returns the
  screen visit of a ViewModel, so each trace that a ViewModel call starts links to the visit of
  that ViewModel's screen.

### What the compiler plugin instruments

The plugin instruments a function when the function:

- is declared in source (not generated), has a body, and is `public`, `internal` or `protected`;
- is not `inline`, `tailrec`, `expect`, `external`, or a property accessor;
- is not `@Composable` and not inside a local or `private` class;
- is not annotated `@NotTraced`, and no enclosing class or file is annotated `@NotTraced`.

The plugin also instruments `fun interface` lambdas and constructors (as `Construction` spans).
A non-suspend function whose declared return type is `Flow` records no `Call` span; each
collection of the returned `Flow` records a `Collect` span and a `FirstValue` span. A function
declared to return `StateFlow` or `SharedFlow` records a `Call` span only. Files under the
module's build directory, such as KSP output, are not instrumented.

The plugin does not propagate the span through a user-declared `inline suspend` function or
through uninstrumented library code that resumes after a suspension. In both cases the callee's
spans start without a parent.

## Gradle setup

The plugins resolve from Maven Central (see the root [README](../README.md#installation)).

### Instrumenting a module

Apply `dev.isaacudy.udytils.trace` to each Kotlin module whose code to instrument. The plugin adds
`trace-runtime` to every main compilation and runs the compiler plugin on every target.

```kotlin
// feature/build.gradle.kts
plugins {
    id("dev.isaacudy.udytils.trace") version "<version>"
}

trace {
    // Package prefixes to instrument; empty instruments every package outside `kotlin`.
    packages.add("feature")

    // False compiles the module without probes. The plugin still rewrites rule references.
    instrument.set(providers.gradleProperty("trace").map { it != "false" }.orElse(true))
}
```

A module that declares rules with `onCalled` or `onConstructed` also applies the plugin: the
compiler plugin replaces those calls with selectors for the referenced declaration. Without the
plugin, `onCalled` and `onConstructed` throw at run time.

The plugin orders itself before the Compose compiler plugin and after the
`dev.isaacudy.udytils.mutation` plugin, so the probes wrap the mutated bodies in a mutation build.

### Selecting by architecture Construct

`dev.isaacudy.udytils.trace-site-table` joins the site manifests of instrumented modules with the
`classification.json` that the [architecture](../architecture/README.md) plugin's
`classifyArchitecture` task writes. The `generateTraceSiteTable` task generates two objects into
the module's sources: `TraceSiteTable`, a `SiteTable` that maps each site to its Constructs, and
`Constructs`, one constant per Construct ID. Only the JVM compilation publishes site manifests,
so a site in code that only a non-JVM source set compiles, such as `iosMain`, has no Constructs.
The feature modules never depend on the architecture catalog: the site table module joins the
two after compilation.

```kotlin
// telemetry/build.gradle.kts
plugins {
    id("dev.isaacudy.udytils.trace-site-table")
}

traceSiteTable {
    classification.set(project(":architecture").layout.buildDirectory.file("reports/architecture/classification.json"))
    packageName.set("com.example.telemetry")
}

dependencies {
    traceSites(project(":feature:client"))
}

tasks.named("generateTraceSiteTable") {
    dependsOn(":architecture:classifyArchitecture")
}
```

```kotlin
val sink = InMemorySpanSink(TraceSiteTable.selecting(Constructs.ClientData.Repository))
```

### Local trace viewer

`dev.isaacudy.udytils.trace-viewer`, applied to the root project, runs a local Jaeger v2 without
Docker:

```
./gradlew traceViewerStart   # downloads Jaeger, checks its SHA-256, starts it: UI on :16686, OTLP/HTTP on :4318
./gradlew traceViewerOpen    # opens http://localhost:16686
./gradlew traceViewerStop
```

`traceViewer { version.set("2.22.0") }` sets the Jaeger release. The binary is stored under the
Gradle user home. Jaeger stores traces in memory, so `traceViewerStop` discards them.

## Analytics events and metrics

The rule DSL in `dev.isaacudy.udytils.trace.rules` maps spans to typed values. `analyticsRules<E>`
builds events of your type `E`; `metricRules<M>` builds timings of your type `M`. A sink class that
you write maps each value to the vendor's event or metric name.

```kotlin
sealed interface AnalyticsEvent {
    data object HomeViewed : AnalyticsEvent
    data object GreetClicked : AnalyticsEvent
    data object GreetingSent : AnalyticsEvent
    data object GreetingFailed : AnalyticsEvent
    data class Greeted(val name: String, val greetingId: String?) : AnalyticsEvent
}

sealed interface Metric {
    data class GreetDuration(val succeeded: Boolean) : Metric
    data object GreetingsLoad : Metric
    data object HomeLoaded : Metric
}

val appAnalyticsRules = analyticsRules<AnalyticsEvent> {
    context { mapOf("session" to sessionId) }
    onScreen(HomeDestination::class).event(Trigger.Start) { AnalyticsEvent.HomeViewed }
    onCalled(HomeViewModel::onGreetClicked).event(Trigger.Start) { AnalyticsEvent.GreetClicked }
    onCalled(Greet::invoke).event {
        when (span.outcome) {
            Outcome.Returned -> AnalyticsEvent.GreetingSent
            is Outcome.Threw -> AnalyticsEvent.GreetingFailed
            else -> null
        }
    }
}

val appMetricRules = metricRules<Metric> {
    onCalled(Greet::invoke).timing { Metric.GreetDuration(succeeded = span.outcome == Outcome.Returned) }
    onCalled(FlowOfGreetings::invoke).firstValue { Metric.GreetingsLoad }
    onConstructed(HomeViewModel::class).scoped { it.viewModelScope }.timing { viewModel ->
        viewModel.state.first { it.greetings.isSuccess() }
        Metric.HomeLoaded
    }
}
```

### Selectors

| Selector | Selects | The rule's instance |
|---|---|---|
| `onCalled(Type::function)` | Calls of the declaration, its overrides and its `fun interface` lambdas | The call's receiver; null for a `fun interface` lambda |
| `onConstructed(Type::class)` | Constructions of an instance whose class is exactly `Type` | The constructed instance |
| `onScreen(Key::class)` (`trace-enro`) | Visits of the Enro destinations whose key is a `Key` | The destination's key |
| `visit(name)` | Visit spans that `Trace.startVisit(name)` opens | The `receiver` passed to `startVisit` |
| `construct(id)` | Calls of every site whose declaration belongs to the architecture Construct | The call's receiver |

`onCalled` takes a reference that names a member or extension function and binds no receiver:
`Greet::invoke`, not `greet::invoke`. The compiler plugin fails the build for a top-level
function or a bound reference. `onCalled` supports functions with up to four parameters.

`onCalled` matches by the declaration that the reference names, so the selector matches every
implementation that the compiler plugin instruments. `construct(id)` matches by implementation site, so a fake
outside the classified production code is never selected.

`onConstructed` skips subclasses: a subclass's construction runs the superclass's initializers
before the subclass's own properties are set. `onScreen` takes the key's class because Enro keys
are often `object`s, for which no constructor reference exists.

### Rule bodies

- `event(trigger) { … }` builds an event when the span starts (`Trigger.Start`) or ends
  (`Trigger.End`, the default). The body returns null to record no event.
- `timing { … }` records the span's duration for each `Call` or `Construction` span.
- `firstValue { … }` records the time from the start of each collection of the returned `Flow` to
  the collection's first value.
- `.scoped { instance -> scope }` runs a suspending body in the instance's `CoroutineScope` after
  the span ends. A scoped `timing` records the time from the span's start until the body returns.
  The body records nothing when the scope is cancelled first.

A rule body runs on the thread that starts or ends the span, so the body reads the instance's
state at that moment. The body receives a `RuleScope` with the `span`. For an `onCalled` selector
the scope is a `CallScope` that also contains the call's `args` (`Args0` to `Args4`) and, when the
call returned, its `result`:

```kotlin
// Greet: fun interface Greet { suspend fun invoke(name: String): Greeting }
onCalled(Greet::invoke).event {
    val (name) = args
    AnalyticsEvent.Greeted(name, greetingId = result?.id)
}
```

The runtime captures arguments and results only for the sites that an `onCalled` rule selects.
Rules read the arguments and the result; no exporter sends either. The span clears the captured values after the span's
sinks run. An exception thrown in a rule body records no value and is not logged.

### Registering the rules

`AnalyticsRules.sink` and `MetricRules.sink` return a `SpanSink`. Each sink takes a `SiteTable`,
your `AnalyticsSink<E>` or `MetricsSink<M>`, and a delivery `CoroutineScope`. The rules run in the
traced code; the delivery scope calls your sink in order, in one coroutine, so a sink that blocks
does not block the traced thread. An exception thrown by your sink drops that one value.

```kotlin
class Telemetry(analytics: AnalyticsSink<AnalyticsEvent>, metrics: MetricsSink<Metric>) : AutoCloseable {
    private val delivery = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val registrations = listOf(
        Trace.addSink(appAnalyticsRules.sink(TraceSiteTable, analytics, delivery)),
        Trace.addSink(appMetricRules.sink(TraceSiteTable, metrics, delivery)),
    )

    override fun close() {
        registrations.forEach { it.close() }
        delivery.cancel()
    }
}
```

A project without the site table passes `SiteTable { emptyList() }`; only the `construct(id)`
selector reads the table.

### Writing an analytics or metrics sink

`AnalyticsSink<E>` and `MetricsSink<M>` are `fun interface`s. The library ships no vendor sink.
Write the vendor mapping as an exhaustive `when`, so a new event type fails to compile until the
sink names it:

```kotlin
class VendorAnalyticsSink(private val client: VendorClient) : AnalyticsSink<AnalyticsEvent> {
    override fun record(event: AnalyticsEvent, context: Map<String, String>) {
        val name = when (event) {
            AnalyticsEvent.HomeViewed -> "home_viewed"
            AnalyticsEvent.GreetClicked -> "greet_clicked"
            AnalyticsEvent.GreetingSent -> "greeting_sent"
            AnalyticsEvent.GreetingFailed -> "greeting_failed"
            is AnalyticsEvent.Greeted -> "greeted"
        }
        client.track(name, context)
    }
}

class VendorMetricsSink(private val client: VendorClient) : MetricsSink<Metric> {
    override fun recordTiming(metric: Metric, durationNanos: Long) {
        val (name, tags) = when (metric) {
            is Metric.GreetDuration -> "greet.duration" to mapOf("succeeded" to metric.succeeded.toString())
            Metric.GreetingsLoad -> "greetings.load" to emptyMap()
            Metric.HomeLoaded -> "home.loaded" to emptyMap()
        }
        client.timing(name, durationNanos / 1_000_000.0, tags)
    }
}
```

### Events with no function call

`Trace.startVisit(name, receiver)` opens a `Visit` span that starts a new trace, and
`Trace.endVisit(span)` ends the visit span. `startVisit` returns null when no sink selects visits named
`name`. Rules select the visit with `visit(name)`. `TraceNavigationPlugin` uses these two calls
for Enro destinations; register the plugin with
`createNavigationModule { plugin(TraceNavigationPlugin()) }`.

### Testing rules

`InMemoryAnalyticsSink` and `InMemoryMetricsSink` store each value in a `StateFlow`;
`InMemorySpanSink` stores each ended span. Register the sink in the test and close the
registration afterwards:

```kotlin
private val analytics = InMemoryAnalyticsSink<AnalyticsEvent>()
private val registration = Trace.addSink(
    appAnalyticsRules.sink(SiteTable { emptyList() }, analytics, CoroutineScope(Dispatchers.Unconfined)),
)

@AfterTest
fun removeSink() = registration.close()
```

`Dispatchers.Unconfined` delivers each value before the call that ended the span returns, so
the test reads `analytics.events.value` directly. The library computes no funnels: a test
asserts the sequence of events, and the analytics vendor computes funnels from the events.

The code under test needs the compiler plugin; a test source set compiled without probes
records no spans.

## Writing a span sink

Implement `SpanSink` to receive spans directly, for example to export spans to a tracing backend
that OTLP does not reach:

```kotlin
class LoggingSpanSink(private val scope: CoroutineScope) : SpanSink {
    private val queue = Channel<Span>(Channel.UNLIMITED)

    init {
        scope.launch { for (span in queue) println("${span.site.name} ${span.kind} ${span.durationNanos} ns ${span.outcome}") }
    }

    override fun flagsFor(site: TraceSite): Int =
        if (site.name.startsWith("com.example.")) SiteFlags.RECORD else 0

    override fun onEnd(span: Span) {
        queue.trySend(span)
    }
}

val registration = Trace.addSink(LoggingSpanSink(scope))
```

- `flagsFor` returns the `SiteFlags` the sink requires for a site: `RECORD` records spans,
  `ARGS` captures argument values, and `ROOT` makes each call of the site start a new trace,
  unless the call runs under a remote parent (see [Propagation between processes](#propagation-between-processes)).
  The runtime stores the combined flags of all sinks on each site when the site registers and
  when a sink is added or removed. The runtime also calls `flagsFor` on the traced thread for
  each recorded span, to choose the sinks that receive the span. `flagsFor` must be cheap and
  must return the same value for the same site.
- `onStart` and `onEnd` run synchronously in the traced code, on the thread that starts or ends
  the span. Queue the span and return.
- A span exposes its site, kind, IDs, parent, `links`, `outcome`, `durationNanos` and
  `attributes`. The call's receiver, arguments and result are `internal`; only rules read those values.
- `Trace.currentSpan` returns the span of the instrumented call running on the current thread,
  and `Trace.spanOf(coroutineContext)` returns the span for uninstrumented suspend code.

## OpenTelemetry

`trace-otlp` exports spans to any OpenTelemetry collector that accepts OTLP/HTTP JSON, such as
Jaeger, the OpenTelemetry Collector, or a vendor's OTLP endpoint. The exporter builds the OTLP
JSON itself over a Ktor `HttpClient`, because the OpenTelemetry Kotlin SDK has no wasmJs target.

```kotlin
val registration = exportTraces(
    endpoint = "http://localhost:4318/v1/traces",
    serviceName = "example-server",
    client = HttpClient(CIO),
)
```

`exportTraces` registers an `OtlpSpanExporter` for every instrumented site, in its own coroutine
scope on `Dispatchers.Default`; closing the returned registration stops the exporter. To select
fewer sites, change the flush interval, or share a scope, construct `OtlpSpanExporter` directly
and register it with `Trace.addSink`:

```kotlin
val exporter = OtlpSpanExporter(
    endpoint = "https://otlp.example.com/v1/traces",
    serviceName = "example-client",
    client = HttpClient(CIO) {
        defaultRequest { header("Authorization", "Bearer $token") }
    },
    scope = scope,
    flushInterval = 5.seconds,
    select = TraceSiteTable.selecting(Constructs.ClientData.Repository, Constructs.ClientUi.ViewModel),
)
val registration = Trace.addSink(exporter)
```

Start a local collector with `./gradlew traceViewerStart` and pass
`http://localhost:4318/v1/traces`. Reading the endpoint from an environment variable, and
calling `exportTraces` only when the variable is set, keeps export off by default.

The exporter:

- posts the queued spans every `flushInterval` (1 second by default) in one OTLP/HTTP JSON
  request. The exporter supports neither gRPC nor protobuf. A failed post drops its batch, and the
  queue has no size limit.
- sets the `service.name` resource attribute to `serviceName` and the instrumentation scope to
  `dev.isaacudy.udytils.trace`. The exporter has no parameters for headers or other resource
  attributes; configure headers on the `HttpClient`.
- names each span `Class.function`, with ` (collect)`, ` (first value)`, ` (visit)` or
  ` (construction)` for the other kinds. Each span has the attributes `code.function`,
  `trace.kind`, `trace.outcome` and the span's runtime attributes, such as `emissions` for a
  `Collect` span. A span whose outcome is `Threw` has status `ERROR` with the exception's
  `toString()`. Every span has kind `INTERNAL`. Argument values and results are never exported.
- exports a `Collect` or `Visit` span twice, because such a span can stay open for the life of a
  screen: at the span's start, a 1 ns record under the span's own IDs; at the span's end, a child
  span named `… (closed)` that covers the whole duration and outcome. A collector therefore stores
  the span and the span's children before the span ends.
- exports `Span.links`, so a trace that a ViewModel call starts links to the screen's visit trace.
- exports every span of the selected sites. The exporter does not sample.
- discards the queued spans on `close()` without a final flush.

A browser client that posts to a collector on another origin requires the collector to allow
that origin (CORS). A client can instead forward its spans to the application's server, which
stores the collector's credentials; the library ships no forwarding sink.

### Propagation between processes

`Span.traceparent` formats a span as a W3C `traceparent` header value, and
`remoteParent(traceparent)` parses one into a `TraceContext`. Spans of code that runs with that
context take the remote trace ID and the remote span as their parent. A site whose sink sets
`SiteFlags.ROOT`, such as a request handler, continues the remote trace in place of starting a
new one.

The client sends the caller's span as a header. With urpc, an interceptor reads the span from the
caller's coroutine context:

```kotlin
val traceparentInterceptor = UrpcClientInterceptor { context ->
    val span = context.callerContext[TraceContext]?.span ?: return@UrpcClientInterceptor
    context.metadata["traceparent"] = span.traceparent
}
```

The server runs each call with the parsed context:

```kotlin
urpcWithKoin(
    // …
    callContext = { call -> call.metadata["traceparent"]?.let(::remoteParent) ?: EmptyCoroutineContext },
)
```

Any other transport follows the same two steps: write `span.traceparent` into the request, and
wrap the handler in `withContext(remoteParent(header) ?: EmptyCoroutineContext)`.

## Performance and limitations

Time added per call on the JVM, measured by the sample's `BenchmarkTest`:

| Call | No sink selects the site | A sink selects the site |
|---|---|---|
| Plain function | +2.4 ns | +75 ns |
| Suspend function | +32 ns | +90 ns |
| Suspend function calling a suspend function | +90 ns | +210 ns |
| Flow emission | +13 ns | +104 ns |

- Each suspend call in instrumented code runs the propagation probes whether or not a sink
  selects the site. The measured cost was between about 100 and 400 ns per suspend call,
  depending on the platform; the JVM was the fastest and JS the slowest. Annotate a hot function
  `@NotTraced` to remove its probes.
- The probes increased the module's JVM jar by 14% (client) and 29% (server), the wasm bundle by
  0.4% and the JS bundle by 0.8%. Set `trace { instrument.set(false) }` to compile a module
  without probes.
- A rule that the compiler plugin cannot resolve, such as `onCalled` in a module without the
  plugin, throws when the rule is built.
- An open `Visit` or `Collect` span is lost when the process dies before the span ends. The
  exporter's start record keeps the span's ID and children in the collector, but not the span's
  duration or outcome.
- Every class in an instrumented package has a construction site, which a `construct(id)`
  selector also selects.
- The runtime cannot exclude sensitive arguments from capture, and the exporter does not sample.
  The runtime discards an exception thrown in a rule body without logging the exception.
- `Outcome.Cancelled` covers coroutine cancellation, `withTimeout`, and a collection that stops
  early (`first()`, `take(n)`). kotlinx.coroutines reports all three with a
  `CancellationException`, so the runtime cannot distinguish them.

## Samples

[`trace/sample`](sample) compiles sample code with the compiler plugin on JVM, iOS, wasmJs and
js, and checks the spans, propagation, links and rules in `commonTest`:

```
./gradlew :trace-sample:jvmTest
```
