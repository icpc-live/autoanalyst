"""Verify and install a trusted release on a single POSIX contest host."""
import argparse
import fcntl
import hashlib
import json
import re
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

BUNDLE = Path(__file__).resolve().parent
COMPONENT = {"api": "api", "main": "katalyzer", "sources": "katalyzer",
             "code-analyzer": "code-analyzer", "icat": "icat"}


def require(condition, reason):
    if not condition:
        raise SystemExit(reason)


def git(repo, *args):
    return subprocess.check_output(["git", "-C", repo, *args], text=True).strip()


def clean_revision(repo, config=False):
    require(Path(git(repo, "rev-parse", "--show-toplevel")).resolve() == repo,
            f"Expected Git repository root at {repo}")
    flags = ["--ignored=matching"] if config else []
    require(not git(repo, "status", "--porcelain", "--untracked-files=all", *flags),
            f"Uncommitted or unexpected files in {repo}")
    if config:
        require((repo / "common.yaml").is_file(), "Missing common.yaml")
        require(not any((repo / p).is_symlink() for p in git(repo, "ls-files", "-z").split("\0")),
                "Keep configuration self-contained")
    return git(repo, "rev-parse", "--verify", "HEAD^{commit}")


def preserve(repo, revision):
    git(repo, "update-ref", f"refs/autoanalyst/releases/{revision}", revision)


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def verify(config):
    sums = {}
    for line in (BUNDLE / "SHA256SUMS").read_text().splitlines():
        sha, name = line.split("  ", 1)
        path = BUNDLE / name
        require(BUNDLE in path.resolve().parents and digest(path) == sha, f"Checksum failed for {name}")
        sums[name] = sha
    require({"release.json", "deploy.py", "compose.yaml"} <= sums.keys(), "Incomplete checksum list")
    release = json.loads((BUNDLE / "release.json").read_text())
    require(release["format"] == 1, "Unsupported release format")
    for key in ("application", "configuration", "liveV3"):
        require(re.fullmatch("[0-9a-f]{40}", release[key]), f"Invalid revision for {key}")
    require(clean_revision(config, config=True) == release["configuration"], "Wrong configuration revision")
    for part, sha in release["components"].items():
        require(part in COMPONENT.values() and sums.get(part + ".zip") == sha, "Distribution identity mismatch")
    return release


def stage(parent, part, release):
    require(part in release["components"], f"No {part} distribution in this release")
    archive = BUNDLE / (part + ".zip")
    identity = {key: release[key] for key in ("application", "configuration", "liveV3", "schema")}
    identity.update(component=part, sha256=release["components"][part])
    record = json.dumps(identity, sort_keys=True) + "\n"
    dest = parent / (release["application"] + "-" + hashlib.sha256(record.encode()).hexdigest()[:16])
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=parent) as tmp:
        with zipfile.ZipFile(archive) as dist:
            for entry in dist.infolist():
                path = Path(entry.filename)
                require(path.parts[0] == part and ".." not in path.parts, "Invalid archive member")
            dist.extractall(tmp)
        tree = Path(tmp) / part
        if part == "icat":
            require((tree / "index.html").is_file() and (tree / "assets").is_dir(), "Invalid iCAT bundle")
        else:
            (tree / "bin" / part).chmod(0o755)
        (tree / "release.json").write_text(record)
        if dest.exists():
            def hashes(root):
                return {p.relative_to(root): digest(p) for p in root.rglob("*") if p.is_file()}
            require(not dest.is_symlink() and hashes(tree) == hashes(dest), f"Modified distribution at {dest}")
        else:
            tree.rename(dest)
    return dest


def switch(link, target):
    temp = link.with_suffix(".new")
    temp.unlink(missing_ok=True)
    temp.symlink_to(target.name)
    temp.replace(link)


def publish(site, tree):
    # Old tabs can still request old chunks after the HTML switch.
    web = site / "web"
    for source in (tree / "assets").rglob("*"):
        if not source.is_file():
            continue
        target = web / source.relative_to(tree)
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            require(digest(target) == digest(source), f"Asset name collision at {target}")
        else:
            temp = web / ".asset.new"
            shutil.copyfile(source, temp)
            temp.replace(target)
    temp = web / ".index.new"
    shutil.copyfile(tree / "index.html", temp)
    temp.replace(web / "index.html")


def compose(site, *args, capture=False):
    command = ["docker", "compose", "--project-directory", str(site), "-f", str(site / "compose.yaml"), *args]
    return subprocess.run(command, cwd=site, text=True, check=True, stdout=subprocess.PIPE if capture else None).stdout


def validate(site, service, tree, native):
    part = COMPONENT[service]
    args = ["validate-config", "--config", str(site / "config") if native else "/config"]
    if part == "katalyzer":
        args.extend(["--worker", service])
    if native:
        subprocess.run([tree / "bin" / part, *args], check=True)
    else:
        compose(site, "run", "-T", "--rm", "--no-deps", "--pull", "never", "--entrypoint",
                f"/app/{tree.name}/bin/{part}", service, *args)


def get_json(url):
    with urllib.request.urlopen(url, timeout=3) as response:
        return json.load(response)


def worker_session(path, service):
    return next((w for w in get_json(path + "/workers")["sessions"] if w["workerId"] == service), {})


def check_running(site, service, tree, base, path, previous):
    # Confirm the running container sees the expected mount, then verify
    # API readiness and that the named worker has replayed this generation.
    expected = (tree / "release.json").read_text()
    require(compose(site, "exec", "-T", service, "cat", "/app/current/release.json", capture=True) == expected,
            "Running distribution differs from the prepared release")
    if service == "code-analyzer":
        return
    deadline = time.monotonic() + 150
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(base + "/health/ready", timeout=3) as response:
                if response.status == 200:
                    active = get_json(path + "/status")["activeGenerationId"]
                    if service == "api":
                        return
                    worker = worker_session(path, service)
                    progress = worker.get("progress") or {}
                    if (worker["sessionId"] != previous and worker.get("generationId") == active
                            and worker["receivedThrough"] >= progress["headSequence"]
                            and (service == "sources" or progress["lag"] == 0)):
                        return
        except (urllib.error.URLError, TimeoutError, KeyError):
            pass
        time.sleep(1)
    raise SystemExit(f"{service}: update not confirmed. Inspect logs and progress before rollback")


def deploy(args):
    site = args.root.resolve()
    config = site / "config"
    release = verify(config)
    if args.action == "verify":
        print(json.dumps(release, indent=2))
        return
    services = args.services or ["icat", "api", "main"]
    initial = args.action == "install"
    require(initial or len(services) == 1, "Choose exactly one service for update or rollback")
    require(len(services) == len(set(services)) and all(s in COMPONENT for s in services), "Invalid service list")
    if not initial and "icat" not in services and not args.native:
        require(args.contest, "Supply --contest for health and progress checks")
    if not args.native and not (site / "compose.yaml").exists():
        require(initial, "Missing site compose.yaml")
        shutil.copyfile(BUNDLE / "compose.yaml", site / "compose.yaml")
    # A fresh API validates the web entry point, so install iCAT first.
    prepared = {}
    for service in sorted(services, key=lambda name: name != "icat"):
        parent = site / "applications" / service
        current = parent / "current"
        tree = stage(parent, COMPONENT[service], release)
        require(initial or current.is_symlink(), f"{service} has not been installed")
        require(not initial or not current.exists() or current.resolve() == tree, "Use update on an installed service")
        if args.action == "rollback":
            require((parent / "previous").resolve() == tree, "Supply the previous release for rollback")
            old = json.loads((current / "release.json").read_text())
            require(service != "api" or release["schema"] == old["schema"], "API schema differs. Review database compatibility")
        if service != "icat":
            validate(site, service, tree, args.native)
        elif initial:
            publish(site, tree)
        prepared[service] = tree
    require(clean_revision(config, config=True) == release["configuration"], "Configuration changed during validation")
    preserve(config, release["configuration"])
    base = args.url.rstrip("/")
    path = base + "/api/v1/contests/" + urllib.parse.quote(args.contest or "", safe="")
    for service, tree in prepared.items():
        current = tree.parent / "current"
        managed = not initial and not args.native and service != "icat"
        previous = None
        if service == "icat" and not initial:
            publish(site, tree)
        if current.resolve() != tree:
            if managed:
                if COMPONENT[service] == "katalyzer":
                    previous = worker_session(path, service).get("sessionId")
                compose(site, "stop", service)
            if current.exists():
                switch(tree.parent / "previous", current.resolve())
            switch(current, tree)
            if managed:
                compose(site, "up", "-d", "--no-deps", "--force-recreate", "--pull", "never", service)
        if managed:
            check_running(site, service, tree, base, path, previous)
        print(service, (tree / "release.json").read_text().strip())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["verify", "install", "update", "rollback"])
    parser.add_argument("services", nargs="*", help="api, main, sources, code-analyzer or icat")
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--native", action="store_true", help="Install only. Operator stops and starts native JVMs.")
    parser.add_argument("--contest")
    parser.add_argument("--url", default="http://127.0.0.1:8100")
    args = parser.parse_args()
    with (args.root / ".deployment.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        deploy(args)
