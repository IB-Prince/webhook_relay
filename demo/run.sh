#!/bin/sh
# Starts a separate copy of the relay with throwaway passwords and sends it example events.
# Ctrl+C removes the copy. Your .env file and your own data are not used.
set -eu
cd "$(dirname "$0")/.."

random() { od -An -N "$1" -tx1 /dev/urandom | tr -d ' \n'; }
demo() { docker compose -p webhook-relay-demo -f compose.yaml -f demo/compose.yaml "$@"; }

export RELAY_PORT="${DEMO_PORT:-8095}" RELAY_ADMIN_USERNAME=admin
POSTGRES_PASSWORD=$(random 16)
RELAY_ADMIN_PASSWORD=$(random 8)
RELAY_ENCRYPTION_KEY=$(random 32)
export POSTGRES_PASSWORD RELAY_ADMIN_PASSWORD RELAY_ENCRYPTION_KEY

trap 'echo; echo "Removing the demo..."; demo down -v --rmi local --timeout 1 >/dev/null 2>&1' EXIT
trap 'exit 0' INT TERM

demo down -v >/dev/null 2>&1 # a leftover database would have an old password
echo "Starting the demo. The first time can take a few minutes..."
demo up -d --build --quiet-pull

echo
echo "Dashboard:  http://localhost:$RELAY_PORT"
echo "Username:   admin"
echo "Password:   $RELAY_ADMIN_PASSWORD"
echo "Press Ctrl+C to stop and remove the demo."
echo
demo logs -f --no-log-prefix demo
