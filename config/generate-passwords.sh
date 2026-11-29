#!/usr/bin/env bash
# Generate the Mosquitto password file with default dev credentials.
# Usage: ./config/generate-passwords.sh
# Requires: mosquitto_passwd (installed with Mosquitto)
#
# Hash format must match the broker image. This repo's docker-compose.yml uses
# eclipse-mosquitto:2.1.4-alpine, which accepts Homebrew Mosquitto 2.1 hashes
# like $7$1000$…. If you still run eclipse-mosquitto:2.0, generate the file
# inside that image instead (host 2.1 hashes are not readable by 2.0):
#   docker run --rm -v "$PWD/config:/c" eclipse-mosquitto:2.0 sh -c \
#     'mosquitto_passwd -c -b /c/pwfile simulator sim_pass_2024 &&
#      mosquitto_passwd -b /c/pwfile detector detect_pass_2024 &&
#      mosquitto_passwd -b /c/pwfile eventstore evt_pass_2024 &&
#      mosquitto_passwd -b /c/pwfile dashboard dash_pass_2024 &&
#      mosquitto_passwd -b /c/pwfile forecaster forecast_pass_2024'

set -euo pipefail

PWFILE="config/pwfile"

echo "=== Generating Mosquitto password file ==="

# Create file with first user, then append the rest
mosquitto_passwd -c -b "$PWFILE" simulator sim_pass_2024
mosquitto_passwd    -b "$PWFILE" detector  detect_pass_2024
mosquitto_passwd    -b "$PWFILE" eventstore evt_pass_2024
mosquitto_passwd    -b "$PWFILE" dashboard  dash_pass_2024
# forecaster matches the "user forecaster" block in acl.conf (forecast service in docker-compose.yml)
mosquitto_passwd    -b "$PWFILE" forecaster forecast_pass_2024

# Permissions: Mosquitto >= 2.1 warns when pwfile is group/world-readable,
# and later versions will refuse it. We do NOT chmod 600 here, because the
# Docker container reads this bind-mounted file as uid 1883 (mosquitto user),
# not as the host user. For a native (non-Docker) broker, run chmod 600 yourself.

echo "Password file written to $PWFILE"
echo "Users: simulator, detector, eventstore, dashboard, forecaster"

# Brief note when the host tool is 2.1+ (Homebrew hashes need a 2.1 broker image).
if mosquitto_passwd --help 2>&1 | head -1 | grep -qE 'mosquitto_passwd version 2\.[1-9]'; then
  echo ""
  echo "Note: host mosquitto_passwd is 2.1+. Hashes must be readable by the broker"
  echo "image. This repo uses eclipse-mosquitto:2.1.4-alpine (OK with Homebrew 2.1)."
  echo "If you still use eclipse-mosquitto:2.0, generate pwfile inside that image"
  echo "(see the comment at the top of this script). Docker is not required here."
fi

echo ""
echo "WARNING: Change these passwords before any non-local deployment."
