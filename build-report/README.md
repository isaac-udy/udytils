# Build report

A Gradle plugin that writes one report when a build fails: compile errors, failed tests,
architecture violations, failed snapshots and other failed tasks, grouped by module.

| Artifact | What it is |
|---|---|
| `build-report-core` | The parsers for compiler output and JUnit XML, and the Markdown, HTML and console renderers |
| `build-report-gradle-plugin` | Gradle plugin (`dev.isaacudy.udytils.build-report`) that collects the failures of a build |

## Setup

Apply the plugin at the root project:

```kotlin
plugins {
    id("dev.isaacudy.udytils.build-report") version "<version>"
}
```

A failed build prints a digest and writes `build/reports/build-failures/`:

- `build-failures.html`: the whole report in one file, with the snapshot images embedded.
- `summary.md`: the summary as GitHub Flavored Markdown.
- `evidence/`: Gradle's HTML and XML results of the failed test tasks, in one folder per task
  (`feature.core.client.unitTest/`), and the snapshot images.

A build that passes deletes the folder. In GitHub Actions a build that passes keeps the folder, so
that a later step can upload the report. `buildReport { outputDirectory.set(…) }` changes the folder.

## GitHub Actions

When `GITHUB_ACTIONS` is `true`, the plugin also:

- adds the summary to the step summary, with links to the source lines.
- prints an error annotation for each compile error, architecture violation and failed snapshot.
  GitHub shows annotations on the pull request diff, at most 10 for each step. The annotation of a
  failed snapshot is on the snapshot's `@Preview` function.
- adds the job's name to the HTML file name, such as `build-failures-tests.html`, because the names
  of unzipped artifacts must be unique in a workflow run. Jobs of one matrix have the same job name,
  so upload their HTML files in a zipped artifact with a unique name.

The report's title is `BUILD_REPORT_TITLE` followed by "failed", or "Build failed" when the variable is
not set. GitHub does not give a step its own name, so the step sets the variable.

Upload the HTML file without a zip, so that a browser can open the file, and link to the file:

```yaml
- name: Build and Test
  run: ./gradlew test --continue
  env:
    BUILD_REPORT_TITLE: Build and Test
- name: Upload the build report
  id: report
  if: failure()
  uses: actions/upload-artifact@v7
  with:
    path: build/reports/build-failures/*.html
    archive: false
    if-no-files-found: ignore
- name: Link the build report
  if: failure() && steps.report.outputs.artifact-url
  run: echo "[Open the HTML report](${{ steps.report.outputs.artifact-url }})" >> "$GITHUB_STEP_SUMMARY"
```

`actions/checkout` deletes the previous run's report from a self-hosted runner. A workflow that sets
`clean: false` must delete `build/reports/build-failures` itself.

A second failed Gradle call in one job replaces the folder, so run a job's tasks in one call with
`--continue`. Each call adds its own summary to the step summary.

## What the plugin reads

- **Failed tasks:** Gradle's task completion events, which include the tasks of included builds.
- **Compile errors:** the output of the Kotlin, KSP and Java compile tasks. Gradle's failure for a
  compile task contains only the first error. For a compile task of an included build, the report can
  contain only that first error, without its file.
  The plugin adds an action to each compile task, so applying the plugin changes the build cache keys of
  those tasks once. Every machine that shares a remote cache must apply the plugin.
- **Tests:** the JUnit XML in `build/test-results/<task>`. A test that fails the same way in several
  tasks is one entry. The Markdown and HTML reports do not contain the output of tests. The files in
  `evidence/` are Gradle's own results and contain the output. GitHub does not mask secrets in
  artifacts.
- **Architecture violations:** the failure messages of `architecture-core`.
- **Snapshots:** the JSON record that the `snapshot` harness writes beside each failure image, or
  the image that Paparazzi's own verifier names in its message.
- **Build scripts and dependencies:** the build's own failure, when no task caused the failure.

## Development

`./gradlew :build-report:core:sampleReport` writes reports from invented failures to
`build-report/core/build/sample-report`.
