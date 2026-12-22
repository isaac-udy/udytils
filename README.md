# udytils

[![CI](https://github.com/isaac-udy/udytils/actions/workflows/ci.yml/badge.svg)](https://github.com/isaac-udy/udytils/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/dev.isaacudy.udytils/core)](https://central.sonatype.com/search?q=g:dev.isaacudy.udytils)

A collection of Kotlin and Kotlin Multiplatform libraries extracted from real projects:
async state modelling, Compose UI helpers, a typed RPC framework, a Postgres + Exposed
toolkit, and an architecture-as-code testing framework.

These libraries are opinionated and built primarily for my own projects, but they are
documented, tested, and published for anyone to use. APIs may still move between minor
versions — pin your versions and read the release notes.

## Modules

| Family | Artifacts (`dev.isaacudy.udytils:*`) | Platforms | What it is |
|---|---|---|---|
| [core](core/README.md) | `core` | JVM, Android, iOS, wasmJs, js | Async state modelling (`AsyncState`), coroutine/flow utilities, error presentation, file caching |
| [ui](ui/README.md) | `ui`, `viewmodel`, `ui-html` | JVM, Android, iOS, wasmJs, js (`ui-html`: js) | Compose Multiplatform components, error dialogs, confirmation + permission flows (built on [Enro](https://github.com/isaac-udy/Enro)); `ViewModelState` lives in `viewmodel`, which has no Compose UI dependency and which `ui` re-exports; `ui-html` renders the confirmation and error dialogs with Compose HTML |
| [snapshot](snapshot/README.md) | `snapshot` | Android host tests | Paparazzi harness for Compose UI: `@Preview`-driven snapshot discovery, directory-grouped goldens, one documented set of device/rendering defaults |
| [urpc](urpc/README.md) | `urpc-protocol`, `urpc-client`, `urpc-client-rest`, `urpc-server`, `urpc-processor`, `urpc-koin` | client: KMP · server: JVM | Typed RPC over Ktor: unary calls over HTTP, streaming + bidirectional calls multiplexed over one WebSocket, with KSP-generated bindings — plus a REST-compatibility client for migrating an existing JSON API |
| [postgres](postgres/README.md) | `postgres-core`, `postgres-koin`, `postgres-codegen`, `postgres-embedded` + Gradle plugin `dev.isaacudy.udytils.postgres` | JVM | Postgres + Exposed toolkit: Flyway-driven schema codegen, custom column types, LISTEN/NOTIFY → Flow bus |
| [web](web/README.md) | `htmx`, `html-snapshot` | JVM | Server-rendered HTML with htmx: typed `hx-*`, `sse-*` and Alpine CSP attributes for kotlinx.html, Ktor request/response helpers, out-of-band list updates, bundled htmx and Alpine builds, and HTML golden snapshots |
| [architecture](architecture/README.md) | `architecture-core`, `architecture-annotations` + Gradle plugin `dev.isaacudy.udytils.architecture` | core: JVM · annotations: KMP | Architecture-as-code: declare rules as Kotlin objects, get generated JUnit 5 tests and generated Markdown documentation |
| [atlas](atlas/README.md) | `atlas-core` + Gradle plugin `dev.isaacudy.udytils.atlas` | JVM | UI atlas generator: scans Enro navigation destinations and Paparazzi goldens, produces an interactive HTML atlas and machine-readable manifest |
| [mutation](mutation/README.md) | `mutation-runtime`, `mutation-compiler-plugin`, `mutation-junit-driver` + Gradle plugin `dev.isaacudy.udytils.mutation` | KMP runtime; JVM tooling | Mutation testing: compiles mutants in once behind a runtime switch, runs each mutant against the JVM or Android host tests that execute it |
| [trace](trace/README.md) | `trace-runtime`, `trace-compiler-plugin`, `trace-otlp`, `trace-enro` + Gradle plugins `dev.isaacudy.udytils.trace`, `dev.isaacudy.udytils.trace-site-table`, `dev.isaacudy.udytils.trace-viewer` | KMP runtime; JVM tooling | Compile-time tracing (beta): a compiler plugin adds span probes to every function, sinks select spans at run time and turn them into typed analytics events, timings or OTLP traces |
| [build-report](build-report/README.md) | `build-report-core` + Gradle plugin `dev.isaacudy.udytils.build-report` | JVM | Reports the failures of a Gradle build: compile errors, failed tests, architecture violations and snapshot differences as one Markdown summary, one HTML file and a console digest, with GitHub Actions step summaries and annotations |

## Installation

All artifacts are on Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("dev.isaacudy.udytils:core:<version>")
}
```

The Gradle plugins (such as `dev.isaacudy.udytils.postgres` and `dev.isaacudy.udytils.architecture`)
are also resolved from Maven Central, which is not in Gradle's default plugin search, so
add it once in `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
```

> The `postgres-*` and `architecture-*` artifacts ship from **v1.3.0**; earlier releases
> contain only `core`, `ui`, and the `urpc-*` artifacts. The `snapshot`,
> `urpc-client-rest`, `trace-*` and `build-report-*` artifacts have not been released yet — they ship in the next version.

## Samples

`samples/` contains a catalog app demonstrating the core and ui modules:

```
./gradlew :samples:app:desktop:desktopRun        # desktop
./gradlew :samples:app:android:installDebug      # android (device/emulator attached)
```

The urpc modules have a self-contained example in [`urpc/sample`](urpc/sample), which
defines an `@Urpc` service interface and round-trips real calls through Ktor's test host
— its tests are the best end-to-end reference for the framework.

## Development

```
./gradlew jvmTest test        # all JVM-side tests (this is what CI runs)
./gradlew iosSimulatorArm64Test   # iOS tests (macOS only)
```

CI builds every PR across JVM, Android, wasm and iOS. Issues and PRs are welcome — for
larger changes, open an issue first to check the direction fits the project's scope.

## License

```
Copyright 2025 Isaac Udy

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0
```
