#!/usr/bin/env bash
# Fail unless the POMs, module manifests, lockfiles, demos, README markers and
# release notes agree on one non-snapshot version. Prints every mismatch
# instead of only the first.
set -euo pipefail

if [ "$#" -ne 1 ] || [ -z "$1" ]; then
    echo "usage: ci/release-gate.sh <version>" >&2
    exit 2
fi
version=$1
root=$(cd "$(dirname "$0")/.." && pwd)
status=0

if [[ "$version" == *-SNAPSHOT ]]; then
    echo "release version must not be a snapshot: $version" >&2
    status=1
fi

if ! python3 "$root/ci/version_files.py" check "$version" --root "$root"; then
    status=1
fi

for manifest in "$root"/*/jeno.toml; do
    module=$(basename "$(dirname "$manifest")")
    if grep -q '^\[deps\.cascade\]' "$manifest"; then
        echo "$module/jeno.toml: retired [deps.cascade] syntax; use [deps] with '<repo>:<version>'" >&2
        status=1
    fi
done

# The IoC module uses SLF4J directly; keep that runtime dependency declared in
# both build manifests so the Maven compatibility build and Jeno cannot drift.
if ! grep -q '"org.slf4j:slf4j-api"' "$root/freeway-ioc/jeno.toml"; then
    echo "freeway-ioc/jeno.toml: missing direct org.slf4j:slf4j-api dependency" >&2
    status=1
fi
if ! grep -q '<artifactId>slf4j-api</artifactId>' "$root/freeway-ioc/pom.xml"; then
    echo "freeway-ioc/pom.xml: missing direct slf4j-api dependency" >&2
    status=1
fi

notes="$root/docs/releases/release-notes-$version.md"
if [ ! -f "$notes" ]; then
    echo "docs/releases/release-notes-$version.md: missing" >&2
    status=1
fi

if [ "$status" -ne 0 ]; then
    exit 1
fi
echo "release gate passed for $version"
