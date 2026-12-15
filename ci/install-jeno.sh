#!/usr/bin/env bash
# Ensure the latest Jeno release is installed.
# An already-installed CLI is compared against the latest release metadata;
# the installer runs only when Jeno is missing or a newer release exists.
set -euo pipefail

JENO="${JENO:-$HOME/.jeno/bin/jeno}"
RELEASE_JSON_URL="https://github.com/dzb/jeno-cargo/releases/latest/download/release.json"
INSTALLER_URL="https://github.com/dzb/jeno-cargo/releases/latest/download/install.sh"

installed_version() {
    "$1" --version 2>/dev/null | sed -n 's/^Jeno \([^ ]*\).*/\1/p' | head -n 1
}

needs_install=1
if [ -x "$JENO" ]; then
    current="$(installed_version "$JENO")"
    latest="$(curl -fsSL "$RELEASE_JSON_URL" \
        | sed -n 's/.*"version":"\([^"]*\)".*/\1/p' | head -n 1)"
    if [ -n "$current" ] && [ -n "$latest" ] && [ "$current" = "$latest" ]; then
        echo "Jeno $current is already the latest release; skipping install"
        needs_install=0
    else
        echo "Jeno ${current:-unknown} differs from latest ${latest:-unknown}; installing latest release"
    fi
else
    echo "Jeno is not installed; installing the latest release"
fi

if [ "$needs_install" -eq 1 ]; then
    if command -v apt-get >/dev/null 2>&1; then
        if [ "$(id -u)" -eq 0 ]; then
            apt-get update -qq
            apt-get install -y -qq minisign
        else
            sudo apt-get update -qq
            sudo apt-get install -y -qq minisign
        fi
    fi
    curl -fsSL "$INSTALLER_URL" -o /tmp/install-jeno.sh
    bash /tmp/install-jeno.sh
fi

if [ -n "${GITHUB_PATH:-}" ]; then
    echo "$HOME/.jeno/bin" >> "$GITHUB_PATH"
fi
"$JENO" --version
