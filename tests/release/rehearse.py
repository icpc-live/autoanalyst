"""Run the shipped installer with real distributions and disposable Git repositories."""
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

_, target, internal, external, port, name = sys.argv
root = Path(target).resolve()
site = root / "site"
config = site / "config"
app = root / "app"
url = "http://127.0.0.1:" + internal
os.environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1", ICAT_API=url, AA_RELEASE_TEST=str(root))


def run(*args, reject=None):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if reject:
        assert result.returncode and reject in result.stdout, result.stdout
    elif result.returncode:
        raise AssertionError(result.stdout)
    return result.stdout.strip()


def commit(repo, message):
    run("git", "-C", repo, "init", "-q")
    run("git", "-C", repo, "add", ".")
    run("git", "-C", repo, "-c", "user.name=Test", "-c", "user.email=test@example.org", "commit", "-qm", message)
    return run("git", "-C", repo, "rev-parse", "HEAD")


def package(part, dest, *live, reject=None):
    run(sys.executable, "-B", app / "deploy/package.py", part, config, *live, reject=reject)
    if not reject:
        with zipfile.ZipFile(app / f"build/releases/autoanalyst-{part}.zip") as archive:
            archive.extractall(root / dest)
        return json.loads((root / dest / "release.json").read_text())


def deploy(bundle, action, *services, reject=None):
    run(sys.executable, root / bundle / "deploy.py", action, *services, "--root", site, "--native", reject=reject)


def variant(part):
    # Give the second fixture a distinct launcher and a new entry chunk, without a second compilation.
    path = app / part / f"build/distributions/{part}.zip"
    with zipfile.ZipFile(path) as source, zipfile.ZipFile(path.with_suffix(".new"), "w") as output:
        if part == "icat":
            entry = re.search(r'src="/icat/([^"]+\.js)"', source.read("icat/index.html").decode())[1]
        for item in source.infolist():
            data = source.read(item)
            if item.filename == "katalyzer/bin/katalyzer":
                data = data.replace(b"\n", b"\necho 'fixture B' >&2\n", 1)
            elif item.filename == "icat/index.html":
                data = data.replace(entry.encode(), b"assets/fixture-b.js")
            elif part == "icat" and item.filename == "icat/" + entry:
                item.filename = "icat/assets/fixture-b.js"
                data += b"\n// fixture B\n"
            output.writestr(item, data)
    path.with_suffix(".new").replace(path)


def prepare():
    for directory in ["deploy", "examples/config", "docs/recovery"]:
        shutil.copytree(directory, app / directory)
    for file in ["api/src/main/resources/schema.sql", "gradle/libs.versions.toml", "tests/e2e/contest.ndjson", "docs/generation-recovery.md"]:
        (app / file).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(file, app / file)
    (app / ".gitignore").write_text("build/\n")
    first = commit(app, "A")
    for part in ["api", "katalyzer", "icat", "code-analyzer"]:
        path = Path(part) / f"build/distributions/{part}.zip"
        (app / path).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, app / path)
    shutil.copytree("examples/config", config)
    shutil.copyfile("tests/e2e/contest.ndjson", config / "cds/contest.ndjson")
    (site / "password").write_text("test")
    (config / "common.yaml").write_text(f"contestId: practice\napiUrl: {url}\ntimeZone: UTC\n")
    (config / "api.yaml").write_text(f"""internal: {{port: {internal}}}
external: {{port: {external}}}
shutdownGracePeriod: 2s
requiredWorkers: [main]
database: {{name: {name}, port: {port}, user: postgres, passwordFile: ../password}}
ingestion: {{settingsFile: cds/settings.json}}
icatDirectory: ../web
""")
    revision = commit(config, "Practice")
    live = root / "live"
    live.mkdir()
    (live / "fixture").touch()
    upstream = commit(live, "Live fixture")
    for repo in [app, config, live]:
        (repo / "unexpected").touch()
        package("icat", None, live, reject="Uncommitted")
        (repo / "unexpected").unlink()
    assert package("icat", "composite", live)["liveV3"] == upstream
    manifest = package("bundle", "release-a")
    assert (root / "release-a/docs/recovery/trim-rule.sql").is_file()
    assert manifest["application"] == first and manifest["configuration"] == revision
    assert manifest["liveV3"] == "4db3b0c158615927499b23172a3906bbbe507d16"
    for repo, sha in [(app, first), (live, upstream), (config, revision)]:
        assert run("git", "-C", repo, "rev-parse", "refs/autoanalyst/releases/" + sha) == sha
    deploy("release-a", "install", "icat", "api", "main", "sources", "code-analyzer")
    (app / "variant").write_text("B")
    second = commit(app, "B")
    for part, dest in [("katalyzer", "worker-b"), ("icat", "web-b")]:
        variant(part)
        assert package(part, dest)["application"] == second
    asset = root / "web-b/icat.zip"
    original = asset.read_bytes()
    asset.write_bytes(original + b"corrupt")
    deploy("web-b", "update", "icat", reject="Checksum failed")
    asset.write_bytes(original)
    (config / "wrong").touch()
    commit(config, "Other configuration")
    deploy("worker-b", "update", "main", reject="Wrong configuration")
    run("git", "-C", config, "checkout", "-q", revision)
    assert (site / "applications/main/current").resolve().name.startswith(first)


running = {}


def start(service):
    part = "api" if service == "api" else "katalyzer"
    args = [] if part == "api" else ["--worker", service]
    with (root / (service + ".log")).open("ab") as out:
        running[service] = subprocess.Popen(
            [site / f"applications/{service}/current/bin/{part}", "serve", "--config", config, *args],
            stdout=out, stderr=subprocess.STDOUT)


def stop(service):
    process = running.pop(service)
    process.terminate()
    try:
        process.wait(12)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()
        raise


def get(path, base=url):
    with urllib.request.urlopen(base + path, timeout=3) as response:
        return response.read()


def sessions():
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        assert all(p.poll() is None for p in running.values()), "Service exited early"
        try:
            get("/health/ready")
            base = "/api/v1/contests/practice"
            active = json.loads(get(base + "/status"))["activeGenerationId"]
            workers = {w["workerId"]: w for w in json.loads(get(base + "/workers"))["sessions"]}
            if (all(w["generationId"] == active and w["receivedThrough"] == w["progress"]["headSequence"]
                    for w in workers.values()) and workers["main"]["progress"]["lag"] == 0):
                return active, workers["sources"]["sessionId"], workers["main"]["sessionId"]
        except (urllib.error.URLError, KeyError, TypeError):
            pass
        time.sleep(0.2)
    raise AssertionError("Workers failed to catch up")


prepare()
try:
    for service in ["api", "main", "sources"]:
        start(service)
    before = sessions()
    release = json.loads(get("/api/v1/contests/practice/status"))["release"]
    installed = json.loads((site / "applications/api/current/release.json").read_text())
    assert all(release[key] == installed[key] for key in ("application", "configuration", "liveV3"))
    def commentary():
        return json.loads(get("/api/contests/contest/commentary", "http://127.0.0.1:" + external))

    entries = commentary()
    assert entries
    for bundle, action in [("worker-b", "update"), ("release-a", "rollback")]:
        stop("main")
        deploy(bundle, action, "main")
        start("main")
        after = sessions()
        assert before[:2] == after[:2] and before[2] != after[2]
        assert commentary() == entries
        before = after
    assert (root / "main.log").read_text().count("fixture B") == 1
    subprocess.run(["sh", "node.sh", "run", "browser", "--", "release.spec.ts",
                    "--output=build/playwright/release"], cwd="icat", check=True)
    assert sessions() == before
except Exception:
    for service in running:
        print((root / (service + ".log")).read_text()[-1800:])
    raise
finally:
    for service in reversed(list(running)):
        stop(service)
