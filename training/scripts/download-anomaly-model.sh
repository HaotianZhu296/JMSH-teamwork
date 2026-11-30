#!/usr/bin/env bash
# Installs the existing trained bundle; never trains or overwrites a different model.
set -euo pipefail
module_dir="$(cd "$(dirname "$0")/.." && pwd)"
destination="${1:-$module_dir/models}"
manifest="$module_dir/integration/anomaly-model.sha256"
url='https://github.com/HaotianZhu296/JMSH-teamwork/releases/download/motor-anomaly-v1/motor-anomaly-v1.zip'
archive_sha='cdb47d3890dc2f88a0d9dc6792cca4c3d39dea268821fdfc9d3bdc6fad720e36'
if command -v sha256sum >/dev/null 2>&1; then
  hash_command=(sha256sum)
else
  hash_command=(shasum -a 256)
fi
if [[ -e "$destination" ]]; then
  if (cd "$destination" && "${hash_command[@]}" -c "$manifest") >/dev/null 2>&1; then
    printf '%s\n' "Verified anomaly bundle already installed at $destination"
    exit 0
  fi
  printf '%s\n' "Refusing to overwrite a different or incomplete model directory: $destination" >&2
  exit 1
fi
temporary="$(mktemp -d "${TMPDIR:-/tmp}/motor-anomaly.XXXXXXXX")"
trap 'rm -rf "$temporary"' EXIT
curl --fail --location --retry 3 --connect-timeout 10 "$url" -o "$temporary/bundle.zip"
printf '%s  %s\n' "$archive_sha" "$temporary/bundle.zip" | "${hash_command[@]}" -c -
mkdir "$temporary/models"
for name in anomaly_if.ser forecast_rf.ser model.properties; do
  unzip -p "$temporary/bundle.zip" "$name" > "$temporary/models/$name"
done
(cd "$temporary/models" && "${hash_command[@]}" -c "$manifest")
mkdir -p "$(dirname "$destination")"
mv "$temporary/models" "$destination"
printf '%s\n' "Installed verified anomaly bundle at $destination"
