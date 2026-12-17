# Profiling (experimental)

CPU profiles from JDK Flight Recorder (JFR), with every sample linked to the span that was current
on the sampled thread, exported as OTLP profiles (`v1development`).

## How it works

- **Span tracking** (`sw.otel.profiling.span.tracking`): every context attach emits a
  `com.solarwinds.opentelemetry.ContextScope` JFR event (trace id, span id, start/end, thread),
  without a stack trace. JFR recordings of the JVM, including ones started with `jcmd`, then
  contain what is needed to link their samples to spans. It follows continuous profiling unless set
  explicitly:

  | `sw.otel.profiling.enabled` | `sw.otel.profiling.span.tracking` | Span tracking |
  |-----------------------------|-----------------------------------|---------------|
  | `false` (default)           | unset                             | off           |
  | `true`                      | unset                             | on            |
  | any                         | `true`                            | on            |
  | any                         | `false`                           | off           |

  Set it to `true` when using the JFR directory without continuous profiling, so `jcmd` recordings
  are linked to spans.
- **Continuous profiling** (`sw.otel.profiling.enabled`): the agent records with JFR and exports a
  profile every export interval.
- **On-demand profiling** (`sw.otel.profiling.jfr.directory`): the agent watches the directory
  and exports every `*.jfr` file saved there, one profile per export interval of the recording, then
  deletes the file. This is how profiling is turned on and off for a running application:

  ```sh
  # with sw.otel.profiling.span.tracking=true for samples linked to spans
  jcmd <pid> JFR.start name=profile settings=profile
  jcmd <pid> JFR.dump name=profile filename=<directory>/profile.jfr   # as often as needed
  jcmd <pid> JFR.stop name=profile
  # or: JFR.start filename=<directory>/profile.jfr ... JFR.stop writes the file when stopped
  ```

  A file is exported once its size is unchanged between two polls
  (`sw.otel.profiling.jfr.directory.poll.interval`, 5s by default).

  Files are parsed inside the application's JVM and exported as this service's data, so:

  - The agent owns the directory. It must not exist when the application starts: the agent creates
    it owner-only (`rwx------`), so nobody else can have prepared or populated it, and deletes it
    with everything in it when the JVM exits, so the next start can create it again. Files not
    exported by then, including `*.failed` ones, are deleted with it.
  - If anything exists at the path at startup, including a symbolic link, the agent never reads from
    it: the directory export is disabled with a warning, continuous profiling is unaffected. This is
    the case after a crash or `kill -9`, or if deleting at exit failed (logged). Delete it manually
    or configure another path.
  - On POSIX file systems the created directory is also checked to be owned by the JVM's user and
    not writable by group or others.
  - Only regular `*.jfr` files are considered; symbolic links are never followed.
  - A file is claimed by an atomic move into an owner-only `.processing` subdirectory before it is
    read, so it cannot be swapped after the checks.
  - Files larger than `sw.otel.profiling.jfr.directory.max.file.size.mb` (100 MB by default), files
    that are not valid recordings and files whose export failed 3 times are moved back as
    `<name>.<timestamp>.failed` and not retried.

## Configuration

Read once at startup, from system properties or the equivalent environment variables
(`SW_OTEL_PROFILING_ENABLED`, ...) only: span tracking is decided before the SDK configuration
exists, and all profiling settings come from the same place.

| Key                                 | Default | Description                                                   |
|-------------------------------------|---------|---------------------------------------------------------------|
| `sw.otel.profiling.enabled`         | `false` | Continuous profiling.                                         |
| `sw.otel.profiling.span.tracking`   | unset   | Span tracking, see above. Unset follows `sw.otel.profiling.enabled`. |
| `sw.otel.profiling.jfr.directory`   | unset   | Directory whose JFR files are exported. Must not exist; the agent creates it. |
| `sw.otel.profiling.jfr.directory.poll.interval` | `5s` | How often the directory is checked (minimum `1s`). |
| `sw.otel.profiling.jfr.directory.max.file.size.mb` | `100` | Larger files are not parsed. Bounds the memory used per file. |
| `sw.otel.profiling.export.interval` | `60s`   | Export interval, and window size for files (minimum `1s`).    |
| `sw.otel.profiling.sample.period`   | `20ms`  | `jdk.ExecutionSample` period for continuous profiling (minimum `1ms`). |

The sample period of a file is taken from the recording's own settings.

The exporter is resolved the same way as the trace, metric and log exporters:
`otel.exporter.otlp.profiles.*` overrides `otel.exporter.otlp.*` for `endpoint`, `protocol`,
`headers`, `compression`, `timeout`, `certificate`, `client.key` and `client.certificate`. With
SolarWinds defaults this means profiles go to the SolarWinds OTLP endpoint with the service key's
bearer token and gzip compression.

- `http/protobuf` (default): the generic endpoint gets `/v1development/profiles` appended, the
  profiles endpoint is used as is. `sw.otel.exporter.proxy.host`/`port` are honored.
- `grpc`: endpoints are used as is (`ProfilesService/Export`). Like the other signals, no proxy.
- `http/json` is not supported for profiles and falls back to `http/protobuf`.

With declarative configuration (`otel.config.file`) the exporter settings are also read from
system properties and environment variables.

## Runtime support

- Requires Java 11+ with JFR. On Java 8, or when JFR is unavailable, span tracking stays off, enabling profiling logs
  a warning and the rest of the agent runs normally. The module is compiled to Java 8 bytecode so the agent can
  call it directly; it checks the Java version before touching JFR.
- Virtual threads (Java 21) are supported: samples and scopes are both keyed by the virtual thread.

## Overhead

Measured on JDK 21 (Apple M-series), context attach + close:

| State                                                 | ns / attach |
|-------------------------------------------------------|-------------|
| span tracking off (no wrapper)                        | ~5          |
| span tracking on, no recording running                | ~6          |
| any recording running (scope event, no stack trace)   | ~160        |
| for comparison: scope event with a stack trace        | ~450+       |

- With span tracking on, registering the scope event initializes JFR (~85ms). It is done on a
  background thread at startup so it does not delay the first request (first attach ~10ms instead
  of ~85ms).
- Continuous profiling adds JFR execution sampling and, every interval, dumping and parsing up to
  two intervals of recording data on a background daemon thread. Recording data is kept on disk for
  at most two export intervals.

## Known limitations

- Spans already current when a recording starts, and spans still open when it is dumped or stopped,
  are not linked for the samples taken at those edges.
- Continuous profiling: scopes open across an export for longer than `min(interval / 2, 10s)` lose
  the link for samples taken before that export. Samples taken after the last export are not sent
  on JVM shutdown, because JFR deletes its chunk files concurrently.
- A file whose export partly succeeds is retried as a whole, so some profiles may be sent twice.
- Parsing a file takes memory in the application's JVM in proportion to the file's size, hence
  the size limit.
- Samples are linked to spans whether the span is sampled or not.
- `jdk.ExecutionSample` only covers threads running Java code; native frames are not collected.
