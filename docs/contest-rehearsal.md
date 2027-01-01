# Single-host contest rehearsal

The native release passed both recovery drills on 2026-12-29. The tested revision is ready for PR review once the branch passes [CI](../.github/workflows/build.yml). Contest deployment still needs verification on the target host.

## Repeat the drill

Use a clean Git checkout and the [build prerequisites](../README.md#build), including JDK 21, Git, Python 3.9+ and `unzip`. Run as a regular user with the pinned live-v3 dependency from JitPack. This opt-in task runs separately from `check`. For a local live-v3 checkout, use the [release tasks](../deploy/OPERATIONS.md#prepare-the-release) that record the checkout revision.

```sh
./gradlew :api:contestRehearsal
```

The [test](../api/src/test/kotlin/org/icpclive/autoanalyst/api/ContestRehearsalTest.kt) copies the four built distributions into a temporary clone, commits a separate practice configuration and invokes the release packager and native installer. It uses loopback services, disposable PostgreSQL, synthetic sources and team files. It prints the manifests, archive checksums and elapsed waits. JUnit removes the temporary site. Existing release archives and the operator's configuration stay untouched.

The default drill replaces `main` with the same code and a committed change to `scoreboardMinInterval` from 2 s to 500 ms. To rehearse a binary upgrade instead, point `previousKatalyzer` at a **trusted** extracted earlier release containing `release.json` and `katalyzer.zip`. Its commit must exist locally and support the practice configuration. See [Prepare the release](../deploy/OPERATIONS.md#prepare-the-release) to build an earlier bundle in a separate checkout. The test runs that revision's packager in the disposable clone, checks the worker checksum and live-v3 revision, and installs the older binary only for `main`. Both binaries use the same configuration in this mode.

```sh
./gradlew :api:contestRehearsal -PpreviousKatalyzer=/path/to/extracted/autoanalyst-katalyzer
```

## Observed recovery

1. With REST reachable and the CLICS stream silent, the API logged `synchronization_timeout` during `initial_data` and exited with code 4. The drill restored the stream after checking the diagnostic and explicitly restarted the API. The test used a six-second deadline.
2. The local upstream served the [reference contest](../tests/e2e/contest.ndjson) with the finish held back and source ZIPs added for 101 and 103. The `sources` worker produced `SmallFixAfterAccepted`. Requests for internal status and submission files returned 404 on the external listener.
3. The drill killed `main` and delivered the finish. The [worker status](../deploy/OPERATIONS.md#monitor-a-running-site) showed `heartbeatOverdue` and positive lag. The installer updated only `main`. Its replacement claimed the recorded session with `--replace-session` and caught up. The active generation and `sources` session stayed unchanged.
4. Code Analyzer committed a team backup to Git and attributed `A.cpp` to `bridges`. The [Chromium scenario](../icat/e2e/contest.spec.ts) checked the edit, standings and commentary, then posted and revised an analyst note, handled an edit conflict, withdrew the note and restored it. The broadcast reader saw nine automatic entries and five revisions of that note.
5. With both workers and the API stopped, the collector committed a second edit and kept the acknowledgement at the first commit. After `--rebuild-contest`, generation 2 replaced generation 1. Both edit IDs matched the Git commits and the acknowledgement reached the new head. Scoreboard rows, commentary IDs, `enteredFeedAt` and the restored note were unchanged. The full replay matched all 14 events and tokens. Reconnecting with the ninth event's token returned exactly the five human revisions.

## Run record

Both runs used Apple Silicon macOS, Temurin 21.0.13.1, Gradle 9.7.0, Git 2.50.1, Python 3.9.6, PostgreSQL 18.7 and Playwright Chromium headless shell build 1208. Dependencies were cached.

```sh
export npm_config_offline=true
./gradlew --offline --warning-mode=fail :api:contestRehearsal -PpreviousKatalyzer="$previous"
./gradlew --offline --warning-mode=fail clean build :api:contestRehearsal
```

Here `previous` pointed to the extracted M7.3 worker release. Practice configuration IDs identify commits in temporary repositories. A repeat run allocates new ports and creates new commits.

| Input | Revision or SHA-256 |
|---|---|
| Application | `1bb5412f036afb30b3cc3e72786bdffc569e906d` |
| Previous worker application | `9e2e8af22c5a8e8e187667515106f78ba699ea06` |
| live-v3 from JitPack | `4db3b0c158615927499b23172a3906bbbe507d16` |
| Binary upgrade configuration | `88f10b4d296d8ea25956719268bc5d00a75ae2fa` |
| Binary upgrade bundle | `f762731b398edc5b1de021226e5512c072a2ea4c8d36fd595c5a26b06b1a1fab` |
| Configuration drill before update | `276b2bf678a11d4146fd30f1ec4ab0270a4f4845` |
| Configuration drill after update | `2ae4454ebc265652f0f92b180aa902cb49dab31e` |
| Configuration drill bundle | `e3ce97d4406ceaf05ac5bb969609c6daf2455f0de59eb4bc64bb335768faf66e` |

| Wait after starting processes | Binary upgrade | Configuration change |
|---|---:|---:|
| Initial readiness | 3.017 s | 2.707 s |
| Replacement worker caught up | 0.659 s | 0.549 s |
| Rebuild readiness | 2.793 s | 2.680 s |

These waits exclude packaging and operator intervention. The binary upgrade drill passed in 37 seconds. The clean build including the configuration drill passed in 4 minutes 23 seconds.

## Remaining checks

- The host had no Docker daemon. Before a Compose deployment, verify image transfer, startup, mounts and restart behavior on the intended host.
- This fixture has two teams, three submissions and one browser. Its timings cannot establish the [optional five-minute recovery goal](autoanalyst-api-design.md#deployment-scale-and-optional-goals) at contest scale. Verify the actual CDS, backup paths and broadcast integration during site practice.
- The optional live-v3 composite build was skipped because there was no local checkout. Automated database backups, Prometheus and AI inference remain outside M7.
