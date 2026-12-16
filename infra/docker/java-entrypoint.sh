#!/usr/bin/env bash
set -eu

EXTRA_DIR="/app/extra-ca"
BASE_CACERTS="${JAVA_HOME}/lib/security/cacerts"
TMP_CACERTS="/tmp/cacerts.jks"

shopt -s nullglob
files=("$EXTRA_DIR"/*.cer "$EXTRA_DIR"/*.crt "$EXTRA_DIR"/*.pem)
if [ "${#files[@]}" -gt 0 ] && [ -r "$BASE_CACERTS" ]; then
    cp "$BASE_CACERTS" "$TMP_CACERTS"
    chmod u+w "$TMP_CACERTS"
    idx=0
    for f in "${files[@]}"; do
        [ -s "$f" ] || continue
        idx=$((idx + 1))
        if grep -q "BEGIN CERTIFICATE" "$f"; then
            part=0
            awk -v dir="/tmp" -v base="extra-${idx}" '
                /-----BEGIN CERTIFICATE-----/ { out=sprintf("%s/%s-%d.pem", dir, base, ++n); inside=1 }
                inside { print > out }
                /-----END CERTIFICATE-----/ { close(out); inside=0 }
            ' "$f"
            for pem in /tmp/extra-"${idx}"-*.pem; do
                part=$((part + 1))
                keytool -importcert -noprompt -trustcacerts \
                    -keystore "$TMP_CACERTS" -storepass changeit \
                    -alias "extra-${idx}-${part}" -file "$pem" >/dev/null 2>&1 || true
                rm -f "$pem"
            done
        else
            keytool -importcert -noprompt -trustcacerts \
                -keystore "$TMP_CACERTS" -storepass changeit \
                -alias "extra-${idx}" -file "$f" >/dev/null 2>&1 || true
        fi
    done
    export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djavax.net.ssl.trustStore=${TMP_CACERTS} -Djavax.net.ssl.trustStorePassword=changeit"
fi

exec java "$@"
