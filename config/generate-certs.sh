#!/usr/bin/env bash
# Generate a self-signed CA and a server certificate for the Mosquitto TLS listener (8883).
# Usage: ./config/generate-certs.sh [output_dir]
#   Default output: config/certs/ (git-ignored; never commit keys)
#   Set FORCE=1 to overwrite existing certificates.
# Works with OpenSSL 3.x and macOS LibreSSL (SAN is added via an extfile).

set -euo pipefail

OUTDIR="${1:-config/certs}"
DAYS=365
SUBJ_CA="/CN=MHD-CA"
SUBJ_SERVER="/CN=mosquitto"
# Hostnames clients may use: localhost (host machine) and mosquitto (docker network)
SAN="DNS:localhost,DNS:mosquitto,IP:127.0.0.1"

# Idempotent: keep existing certs unless FORCE=1
if [[ -f "$OUTDIR/server.crt" && "${FORCE:-0}" != "1" ]]; then
    echo "Certificates already exist in $OUTDIR - nothing to do (set FORCE=1 to regenerate)."
    exit 0
fi

mkdir -p "$OUTDIR"

echo "=== Generating CA key and certificate ==="
openssl genrsa -out "$OUTDIR/ca.key" 2048
openssl req -new -x509 -days "$DAYS" -key "$OUTDIR/ca.key" \
    -out "$OUTDIR/ca.crt" -subj "$SUBJ_CA"

echo "=== Generating server key and certificate (SAN: $SAN) ==="
openssl genrsa -out "$OUTDIR/server.key" 2048
openssl req -new -key "$OUTDIR/server.key" \
    -out "$OUTDIR/server.csr" -subj "$SUBJ_SERVER"

# Extension file: subjectAltName is what TLS clients check against the hostname
EXTFILE="$OUTDIR/server.ext"
cat > "$EXTFILE" <<EOF
basicConstraints = CA:FALSE
keyUsage = digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
subjectAltName = $SAN
EOF

openssl x509 -req -in "$OUTDIR/server.csr" -CA "$OUTDIR/ca.crt" \
    -CAkey "$OUTDIR/ca.key" -CAcreateserial \
    -out "$OUTDIR/server.crt" -days "$DAYS" -extfile "$EXTFILE"
rm -f "$OUTDIR/server.csr" "$OUTDIR/ca.srl" "$EXTFILE"

# Private keys readable by owner only
chmod 600 "$OUTDIR/ca.key" "$OUTDIR/server.key"

echo "=== Certificates generated in $OUTDIR ==="
echo "Start the broker with TLS enabled:"
echo "  docker compose -f docker-compose.yml -f docker-compose.tls.yml up -d"
