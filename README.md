# AutoAnalyst v3

AutoAnalyst helps programming contest analysts follow submissions, standings and team activity, write commentary and share updates with a broadcast.

**The rewrite is underway on `autoanalyst-v3`.** The API currently supports configuration validation and health checks. PostgreSQL startup and contest processing are still ahead. For the existing application, see [master](https://github.com/icpc-live/autoanalyst/tree/master).

## How the components fit together

The AutoAnalyst API ingests a contest through live-v3, stores its history in PostgreSQL and provides replayable feeds. Katalyzer computes standings and automatic commentary. Code Analyzer tracks edits from team backups. Analysts use iCAT to explore the contest and contribute notes. Broadcast clients receive commentary through the existing CLICS interface.

- [Design](docs/autoanalyst-api-design.md) covers the component contracts, replay and recovery guarantees.
- [Implementation plan](docs/implementation-plan.md) tracks milestones, verification steps and planned build commands.
- [Repository guide](AGENTS.md) describes the development workflow.
- [Recovery runbook](docs/generation-recovery.md) covers a runaway rule or oversized generation.

## Build

Set `JAVA_HOME` to a JDK 21 installation and run the wrapper from the repository root.

```sh
./gradlew --version
./gradlew build
```

The first run downloads Gradle, plugins and dependencies. The build includes API configuration tests and process tests that run the packaged launcher on temporary loopback ports. Use `./gradlew :api:test` to run them separately.

Register each module in [settings.gradle.kts](settings.gradle.kts). Applying `alias(libs.plugins.kotlin.jvm)` in a module's `plugins` block selects the shared Java 21 toolchain and Kotlin test setup on JUnit Platform. Pin library and plugin versions in the [version catalog](gradle/libs.versions.toml).

## Run the API

From the root, validate the [example configuration](examples/config) and start the packaged server.

```sh
./gradlew :api:installDist
api/build/install/api/bin/api validate-config --config examples/config
api/build/install/api/bin/api serve --config examples/config
```

Both commands read [common.yaml](examples/config/common.yaml) and [api.yaml](examples/config/api.yaml) once from the selected directory. Validation checks the same settings and referenced files as startup without opening sockets. Invalid configuration exits with code 2. A listener startup failure exits with code 1.

The examples bind to loopback. In another terminal, check the internal listener.

```sh
curl -i http://127.0.0.1:8100/health/live
curl -i http://127.0.0.1:8100/health/ready
```

Liveness returns HTTP 200 while the API is serving requests. Readiness currently requires both listeners to be started and returns 503 while unavailable. The external listener on port 8099 returns 404 for all paths until the commentary routes arrive in M3.

The packaged server writes JSON logs to stdout. For readable local logs use `./gradlew :api:run --args="serve --config examples/config"`. Ctrl+C or SIGTERM shuts down both listeners. The default shutdown budget is 30 seconds.

Keep contest configuration in its own repository. Use exact YAML field names and one mapping per file. Duplicate keys, unknown fields, anchors and environment substitutions are rejected. When configuring the optional database section, mount a nonempty password file outside Git. Relative paths resolve against the referring YAML file. Validation reads the password without connecting to PostgreSQL.

## Reference contest

The [local replay fixture](tests/e2e/contest.ndjson) contains 17 CLICS events from the [legacy end-to-end test](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/test_contest.py). Both teams attempt Bridges, whose ID is `bridges` and label is A.

| Contest minute | Team | Submission | Result |
|---|---|---|---|
| 3 | North (Owls) | 101 | Wrong answer |
| 7 | South (Foxes) | 102 | Accepted, first solve |
| 12 | North (Owls) | 103 | Accepted |

South finishes first with 7 penalty minutes. North finishes second with 32, including 20 minutes for the wrong answer. The fixture contains only contest events. The browser scenario adds edit activity and an analyst note separately.

## License

[MIT](LICENSE.md)
