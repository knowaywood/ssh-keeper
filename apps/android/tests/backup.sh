#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
KEEPER_EXCHANGE=$(mktemp -d)
export KEEPER_EXCHANGE
trap 'rm -rf "$KEEPER_EXCHANGE"' EXIT
cargo test -p ssh-keeper-core android_exchange -- --ignored
test -s "$KEEPER_EXCHANGE/desktop.sshk"
apps/android/tests/ui.sh
test -s "$KEEPER_EXCHANGE/android.sshk"
cargo test -p ssh-keeper-core android_exchange -- --ignored
