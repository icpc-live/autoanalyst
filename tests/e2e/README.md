# Katalyzer and iCAT end-to-end test

GitHub Actions runs this test on every pull request. The
[workflow](../../.github/workflows/e2e.yml) uses the runner's Chrome, PHP
and MySQL binaries. A new push cancels any previous run for the same PR.

Run as a regular user with JDK 21, Python 3.10+, MySQL 8.4 (`mysqld` and
`mysql` on PATH), and PHP 8 CLI with `mysqli` and `allow_url_fopen` enabled.
Set `JAVA_HOME` to the JDK. From the repository root, set up Playwright once.

```sh
python3 -m venv /tmp/autoanalyst-venv
. /tmp/autoanalyst-venv/bin/activate
python3 -m pip install -r tests/e2e/requirements.txt
python3 -m playwright install chromium
```

To use an existing Chrome installation, set `E2E_CHROME` to its executable
path and skip the Chromium download.

Run the test with the virtual environment active.

```sh
./katalyze/gradlew -p katalyze e2eTest
```

The task builds the current distribution and runs the browser test separately
from the JVM test suite. The test starts a fresh MySQL instance, imports
`create_icat_instance.sql` over its private socket, and runs Katalyzer and
PHP with temporary configuration and dynamic ports. It needs no existing
database, root config, Apache or live CDS. The PHP router forwards the two
scoreboard requests to Katalyzer. Services and test data are removed on exit.

The fixture contains one wrong answer followed by two solves. South wins
with 7 minutes. North solves at minute 12 with a 20-minute penalty. The test
checks the persisted submissions, automatic commentary, an analyst note
posted in the browser and received over the open NDJSON stream, both
commentary endpoints, and navigation from the scoreboard to problem and
team details. One seeded file edit exercises both activity readers without
running the optional team backup collector.

Use MySQL for this test. With MariaDB 11.4, the current MySQL JDBC driver
fails during metadata discovery on the missing `RESERVED` column.
