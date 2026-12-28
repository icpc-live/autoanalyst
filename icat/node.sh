#!/bin/sh
set -eu
cd "$(dirname "$0")"
version=22.22.0
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) platform=darwin-arm64; checksum=5ed4db0fcf1eaf84d91ad12462631d73bf4576c1377e192d222e48026a902640 ;;
  Darwin-x86_64) platform=darwin-x64; checksum=5ea50c9d6dea3dfa3abb66b2656f7a4e1c8cef23432b558d45fb538c7b5dedce ;;
  Linux-aarch64) platform=linux-arm64; checksum=25ba95dfb96871fa2ef977f11f95ea90818c8fa15c0f2110771db08d4ba423be ;;
  Linux-x86_64) platform=linux-x64; checksum=c33c39ed9c80deddde77c960d00119918b9e352426fd604ba41638d6526a4744 ;;
  *) echo "Unsupported Node build platform" >&2; exit 1 ;;
esac
name=node-v$version-$platform
dir="$PWD/../.gradle/$name"
if [ ! -x "$dir/bin/npm" ]; then
  mkdir -p "$PWD/../.gradle"
  archive="$dir.tar.gz"
  curl -fsSL --retry 3 "https://nodejs.org/dist/v$version/$name.tar.gz" -o "$archive"
  echo "$checksum  $archive" | shasum -a 256 -c -
  tar xzf "$archive" -C "$PWD/../.gradle"
fi
export PATH="$dir/bin:$PATH"
exec npm --no-audit --no-fund "$@"
