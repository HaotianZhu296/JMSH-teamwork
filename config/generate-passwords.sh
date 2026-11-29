#!/usr/bin/env bash
# Generate the Mosquitto password file with default dev credentials.
# Usage: ./config/generate-passwords.sh
# Requires: mosquitto_passwd (installed with Mosquitto)

set -euo pipefail

PWFILE="config/pwfile"

echo "=== Generating Mosquitto password file ==="

# Create file with first user, then append the rest
mosquitto_passwd -c -b "$PWFILE" simulator sim_pass_2024
mosquitto_passwd    -b "$PWFILE" detector  detect_pass_2024
mosquitto_passwd    -b "$PWFILE" eventstore evt_pass_2024
mosquitto_passwd    -b "$PWFILE" dashboard  dash_pass_2024
# forecaster matches the "user forecaster" block in acl.conf (no service uses it yet)
mosquitto_passwd    -b "$PWFILE" forecaster forecast_pass_2024

# Permissions: Mosquitto >= 2.1 warns when pwfile is group/world-readable,
# and later versions will refuse it. We do NOT chmod 600 here, because the
# Docker container reads this bind-mounted file as uid 1883 (mosquitto user),
# not as the host user. For a native (non-Docker) broker, run chmod 600 yourself.

echo "Password file written to $PWFILE"
echo "Users: simulator, detector, eventstore, dashboard, forecaster"
echo ""
echo "WARNING: Change these passwords before any non-local deployment."
