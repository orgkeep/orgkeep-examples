#!/bin/sh
# Makes the certificates of the TLS variant of the demo (docker-compose.tls.yaml): an internal certificate authority
# (CA) and one certificate per component that listens in TLS (keycloak, orgkeep, postgres).
#
# Run by the one-shot service "certs" of docker-compose.tls.yaml, which mounts this script and four named volumes.
# Nothing to run by hand. Each private key lives in the volume of its own component, so a container never sees the
# key of another one:
#
#   volume "ca"             /certs/ca/ca.crt          the CA certificate: every client trusts it, to verify the
#                                                     certificate of the server it calls (public)
#                           /certs/ca/truststore.p12  the same CA as a Java trust store, password "changeit", for
#                                                     the demo APIs, which are JVMs (public)
#   volume "keycloak_cert"  /certs/keycloak/server.crt and server.key    SAN keycloak
#   volume "orgkeep_cert"   /certs/orgkeep/server.crt and server.key     SAN orgkeep
#   volume "postgres_cert"  /certs/postgres/server.crt and server.key    SAN postgres
#
# (A component mounts its own volume as /certs/tls, and the volume "ca" as /certs/ca.)
#
# The private key of the CA is never written to a volume: it only lives in a temporary directory, removed at the
# end. So nobody can issue a certificate afterwards, and renewing means starting over (see below).
#
# Safe to run again: if every file is there, valid for at least 30 more days, signed by the CA, and each key matches
# its certificate, nothing is touched. Otherwise everything is made again (a new CA, so all the certificates change
# together): restart the other services after that, they read the files at startup. To renew by hand, remove the
# volumes: "docker compose -f docker-compose.yaml -f docker-compose.tls.yaml down -v" (this removes the database too).
#
# ca.crt is the completion marker: removed first, written last. A run that stops halfway leaves no ca.crt, so the
# next run starts over instead of trusting half-written files.

set -eu

CERTS=/certs
DAYS=3650          # 10 years: a demo should never see its certificates expire
MIN_LEFT=2592000   # 30 days, in seconds: below this, the certificates are made again
TRUST_PASSWORD=changeit   # of truststore.p12: it only holds a public certificate, the password is no secret

# Owner of each private key: the user of the container that reads it. 0600 and owned by that user, since PostgreSQL
# refuses a key readable by others, and the others should not read it anyway.
KEYCLOAK_UID=1000
ORGKEEP_UID=185
POSTGRES_UID=999

uid_of() {
  case "$1" in
    keycloak) echo "$KEYCLOAK_UID" ;;
    orgkeep) echo "$ORGKEEP_UID" ;;
    postgres) echo "$POSTGRES_UID" ;;
  esac
}

# Still good? Every file exists, each certificate is signed by the CA and expires in more than MIN_LEFT seconds, and
# each key is the one of its certificate (same public key).
still_valid() {
  for f in ca/ca.crt ca/truststore.p12; do
    [ -f "$CERTS/$f" ] || return 1
  done
  openssl x509 -in "$CERTS/ca/ca.crt" -noout -checkend "$MIN_LEFT" >/dev/null || return 1
  for name in keycloak orgkeep postgres; do
    crt="$CERTS/$name/server.crt"
    key="$CERTS/$name/server.key"
    [ -f "$crt" ] && [ -f "$key" ] || return 1
    openssl verify -CAfile "$CERTS/ca/ca.crt" "$crt" >/dev/null 2>&1 || return 1
    openssl x509 -in "$crt" -noout -checkend "$MIN_LEFT" >/dev/null || return 1
    [ "$(openssl x509 -in "$crt" -noout -pubkey)" = "$(openssl pkey -in "$key" -pubout)" ] || return 1
  done
}

# Owner and mode of the files: done at every run, so a volume made by an older run is fixed too.
set_permissions() {
  chmod 755 "$CERTS/ca"
  chmod 644 "$CERTS/ca/truststore.p12"
  for name in keycloak orgkeep postgres; do
    chmod 755 "$CERTS/$name"
    chmod 644 "$CERTS/$name/server.crt"
    chmod 600 "$CERTS/$name/server.key"
    chown "$(uid_of "$name")":"$(uid_of "$name")" "$CERTS/$name/server.key"
  done
}

if still_valid; then
  echo "certs: the certificates in $CERTS are still valid, nothing to do"
  set_permissions
  exit 0
fi

echo "certs: making the certificates"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# 1. The CA: a key and a self-signed certificate (marked as a CA, which may sign certificates)
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out "$WORK/ca.key"
openssl req -x509 -new -key "$WORK/ca.key" -sha256 -days "$DAYS" -subj "/CN=Demo internal CA" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -out "$WORK/ca.crt"

# 2. One certificate per component, signed by the CA. The SAN (subject alternative name) is the name the clients
# use to call it, here the service name of the compose file. extendedKeyUsage serverAuth: a TLS server certificate.
for name in keycloak orgkeep postgres; do
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/$name.key"
  openssl req -new -key "$WORK/$name.key" -subj "/CN=$name" -out "$WORK/$name.csr"
  printf 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:%s\n' \
    "$name" > "$WORK/$name.ext"
  openssl x509 -req -in "$WORK/$name.csr" -CA "$WORK/ca.crt" -CAkey "$WORK/ca.key" -CAcreateserial \
    -sha256 -days "$DAYS" -extfile "$WORK/$name.ext" -out "$WORK/$name.crt"
done

# 3. The Java trust store of the demo APIs. A store holding only a certificate needs -jdktrust: without it Java does
# not see the certificate as trusted. (-jdktrust needs a recent openssl: if this fails, the postgres:16 image you
# have is old, "docker compose pull postgres" gets the current one.)
openssl pkcs12 -export -nokeys -in "$WORK/ca.crt" -out "$WORK/truststore.p12" \
  -jdktrust anyExtendedKeyUsage -passout "pass:$TRUST_PASSWORD"

# 4. Into the volumes. The CA key stays in $WORK and goes away with it. ca.crt goes last, through a temporary name
# and mv (atomic), after the marker of the previous run is removed.
rm -f "$CERTS/ca/ca.crt"
mkdir -p "$CERTS/ca"
cp "$WORK/truststore.p12" "$CERTS/ca/truststore.p12"
for name in keycloak orgkeep postgres; do
  cp "$WORK/$name.crt" "$CERTS/$name/server.crt"
  cp "$WORK/$name.key" "$CERTS/$name/server.key"
done
set_permissions
cp "$WORK/ca.crt" "$CERTS/ca/ca.crt.tmp"
chmod 644 "$CERTS/ca/ca.crt.tmp"
mv "$CERTS/ca/ca.crt.tmp" "$CERTS/ca/ca.crt"
echo "certs: done"
