#!/usr/bin/env bash
set -euo pipefail

source_dir=$1
ndk=$2
binary=$3
go_version=go1.25.14
ndk_version=28.2.13676358
version=MatriX.151-gostex.1
export GOTOOLCHAIN=local GOPROXY=off GOENV=off GOFLAGS= GOWORK=off
test "$(go env GOVERSION)" = "$go_version"
test "$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' "$ndk/source.properties")" = "$ndk_version"

case "$(uname -s)" in
  Linux) host=linux-x86_64 ;;
  Darwin) host=darwin-x86_64 ;;
  *) printf '%s\n' 'An Android NDK Linux or Darwin toolchain is required.' >&2; exit 1 ;;
esac
compiler="$ndk/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android21-clang"
test -x "$compiler"
cd "$source_dir/server"
export CGO_ENABLED=1 GOOS=android GOARCH=arm64 CC="$compiler"
export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"
go build -mod=vendor -buildvcs=false -trimpath -tags=nosqlite \
  -ldflags="-s -w -checklinkname=0 -buildid= -X server/version.Version=$version" \
  -o "$binary" ./cmd
