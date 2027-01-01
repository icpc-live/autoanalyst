"""Build a transport archive from Gradle's distZip outputs. Run via release*."""
import json
import re
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path

from deploy import clean_revision, digest, git, preserve, require

APP = Path(__file__).resolve().parents[1]
PARTS = ("api", "katalyzer", "code-analyzer", "icat")


def package(name, config_path, live_path=None):
    parts = PARTS if name == "bundle" else (name,)
    require(set(parts) <= set(PARTS), "Unknown component")
    config = Path(config_path).resolve()
    require(config != APP, "Use a separate contest configuration repository")
    app_revision = clean_revision(APP)
    config_revision = clean_revision(config, config=True)
    live = Path(live_path).resolve() if live_path else None
    catalog = (APP / "gradle/libs.versions.toml").read_text()
    pin = re.search(r'^live = "([0-9a-f]+)"', catalog, re.M)[1]
    published = re.search(r'^liveRevision = "([0-9a-f]{40})"', catalog, re.M)[1]
    require(published.startswith(pin), "liveRevision does not match the live-v3 dependency")
    live_revision = clean_revision(live) if live else published
    manifest = {
        "format": 1,
        "application": app_revision,
        "configuration": config_revision,
        "liveV3": live_revision,
        "liveSource": "checkout" if live else "jitpack",
        "tags": git(APP, "tag", "--points-at", "HEAD").splitlines(),
        "schema": digest(APP / "api/src/main/resources/schema.sql"),
        "components": {},
    }
    output = APP / "build/releases"
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as temp:
        root = Path(temp) / "release"
        root.mkdir()
        for part in parts:
            archive = f"{part}.zip"
            source = APP / part / "build/distributions" / archive
            with zipfile.ZipFile(source) as dist:
                entry = "index.html" if part == "icat" else f"bin/{part}"
                require(f"{part}/{entry}" in dist.namelist(), f"Wrong distribution for {part}")
            shutil.copyfile(source, root / archive)
            manifest["components"][part] = digest(root / archive)
        for file in ("deploy.py", "compose.yaml", "Dockerfile.runtime", "images.sh", "OPERATIONS.md"):
            shutil.copyfile(APP / "deploy" / file, root / file)
        # Only tracked examples travel with the tools. Never copy site configuration.
        for file in git(APP, "ls-files", "docs/recovery", "docs/generation-recovery.md").splitlines():
            target = root / file
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(APP / file, target)
        for file in git(APP, "ls-files", "examples/config").splitlines():
            target = root / file
            target.parent.mkdir(parents=True, exist_ok=True)
            override = APP / "deploy/config" / Path(file).relative_to("examples/config")
            shutil.copyfile(override if override.is_file() else APP / file, target)
        shutil.copyfile(APP / "tests/e2e/contest.ndjson", root / "examples/config/cds/contest.ndjson")
        (root / "release.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
        files = sorted(p for p in root.rglob("*") if p.is_file())
        (root / "SHA256SUMS").write_text("".join(f"{digest(p)}  {p.relative_to(root)}\n" for p in files))
        filename = f"autoanalyst-{name}.zip"
        with zipfile.ZipFile(Path(temp) / filename, "w") as bundle:
            for path in files + [root / "SHA256SUMS"]:
                bundle.write(path, path.relative_to(root))
        for repo, rev in [(APP, app_revision), (config, config_revision), (live, live_revision)]:
            if repo:
                require(clean_revision(repo, config=repo == config) == rev, "Revision changed during packaging")
                preserve(repo, rev)
        (Path(temp) / filename).replace(output / filename)
        print(f"{output / filename}  {digest(output / filename)}")


if __name__ == "__main__":
    package(*sys.argv[1:])
