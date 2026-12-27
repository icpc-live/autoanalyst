# AutoAnalyst v3

AutoAnalyst helps programming contest analysts follow submissions, standings and team activity, write commentary and share updates with a broadcast.

**The rewrite is underway on `autoanalyst-v3`.** The API currently supports configuration validation, PostgreSQL startup, health checks and a versioned contest status resource. Contest ingestion is still ahead. For the existing application, see [master](https://github.com/icpc-live/autoanalyst/tree/master).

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

The first run downloads Gradle, plugins and dependencies. Use `./gradlew test` for unit tests and `./gradlew integrationTest` for database and packaged API tests. Both run during `check` and `build`. Run `./gradlew lint` to check Kotlin compilation and style or `./gradlew format` to apply ktlint fixes. [CI](.github/workflows/build.yml) runs the build on every push and retains test reports for seven days.

Integration tests start a temporary PostgreSQL 18.7 server through Zonky on Linux x86-64 or Apple Silicon. Run as a regular user with an executable temporary directory. Each test gets an isolated database cloned from a prepared template or, for fresh startup tests, from PostgreSQL's empty template. All connections stay on loopback. Tests need no Docker, local database installation or contest credentials.

Register each module in [settings.gradle.kts](settings.gradle.kts). Applying `alias(libs.plugins.kotlin.jvm)` in a module's `plugins` block selects the shared Java 21 toolchain and Kotlin test setup on JUnit Platform. Pin library and plugin versions in the [version catalog](gradle/libs.versions.toml).

## Run the API

Copy the [example configuration](examples/config) into a separate contest configuration directory. Set `database` in [api.yaml](examples/config/api.yaml) to a dedicated PostgreSQL database and a role that can create tables in its empty `public` schema. Mount the role's password in a nonempty text file outside Git and set `passwordFile` to its path. Relative paths resolve against the YAML file. The API reads the password once, stripping trailing line endings.

From the root, substitute your directory for `/path/to/contest` and run the packaged server.

```sh
./gradlew :api:installDist
api/build/install/api/bin/api validate-config --config /path/to/contest
api/build/install/api/bin/api serve --config /path/to/contest
```

Both commands read [common.yaml](examples/config/common.yaml) and [api.yaml](examples/config/api.yaml) once from the selected directory. Use exact YAML field names and one mapping per file. Duplicate keys, unknown fields, anchors and environment substitutions are rejected. Validation checks settings and files offline. Invalid configuration exits with code 2.

Before binding either port, `serve` initializes an empty schema from [schema.sql](api/src/main/resources/schema.sql) or checks the existing Flyway history and applies pending contest upgrades. A database or listener startup failure exits with code 1. If history validation fails, check the deployed branch and [schema lifecycle](docs/autoanalyst-api-design.md#schema-lifecycle) before restarting. Never reset a contest database.

The examples bind to loopback. In another terminal, check the internal listener.

```sh
curl -i http://127.0.0.1:8100/health/live
curl -i http://127.0.0.1:8100/health/ready
```

Liveness returns HTTP 200 while the API is serving requests. Readiness requires both listeners and a working database connection. A temporary database outage returns 503 on readiness while liveness stays at 200. The external listener on port 8099 returns 404 for all paths until the commentary routes arrive in M3.

The packaged server writes JSON logs to stdout. For readable local logs use `./gradlew :api:run --args="serve --config /path/to/contest"`. Ctrl+C or SIGTERM shuts down both listeners and closes the pool. The default shutdown budget is 30 seconds.

## Internal API

Open [Swagger UI](http://127.0.0.1:8100/swagger) on the running internal server. It loads the [generated OpenAPI 3.1 document](http://127.0.0.1:8100/api/v1/openapi.json) and all its assets locally. Try the status request with the contest ID from `common.yaml`.

```sh
curl http://127.0.0.1:8100/api/v1/contests/practice/status
```

```json
{"contestId":"practice","databaseAvailable":true}
```

The status response stays readable during a database outage and reports `databaseAvailable: false`. A different contest ID returns HTTP 404 with code `contest_not_found`. The external listener exposes neither the status resource nor these documentation routes.

Kotlin consumers depend on `:api-client` and reuse one `AutoAnalystClient` per server. Call the suspending method from a coroutine and close the client on shutdown.

```kotlin
import org.icpclive.autoanalyst.client.AutoAnalystClient

suspend fun main() {
    AutoAnalystClient("http://127.0.0.1:8100").use { client ->
        println(client.contestStatus("practice"))
    }
}
```

Update the [wire models](api-model/src/main/kotlin/org/icpclive/autoanalyst/model), [route descriptions](api/src/main/kotlin/org/icpclive/autoanalyst/api/ContestRoutes.kt), client and [contract fixtures](api/src/test/resources/contracts/v1) together. The packaged API tests compare the JSON responses, generated examples and Kotlin decoding.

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
