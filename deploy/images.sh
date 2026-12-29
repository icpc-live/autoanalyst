#!/bin/sh
set -eu
cd "$(dirname "$0")"
checksum() {
    if command -v sha256sum >/dev/null; then
        sha256sum "$@"
    else
        shasum -a 256 "$@"
    fi
}
case "${1:-}" in
  save)
    docker build --pull -t autoanalyst-runtime:21 - < Dockerfile.runtime
    docker pull postgres:18
    docker image save -o runtime-images.tar autoanalyst-runtime:21 postgres:18
    checksum runtime-images.tar > runtime-images.sha256
    ;;
  load)
    checksum -c runtime-images.sha256
    docker image load -i runtime-images.tar
    ;;
  *) echo 'Usage: sh images.sh save|load' >&2; exit 2 ;;
esac
