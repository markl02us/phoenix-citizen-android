#!/usr/bin/env bash
# Re-sign a release APK with APK Signature Scheme v3.2 (hybrid ML-DSA-87 + ECDSA P-384) on top of
# the unchanged v2/v3 signature by the original ADRIZ RSA-4096 key (K0, cert 1c1df343...856833).
#   tools/sign_v32_hybrid.sh <in.apk> <out.apk>
# Needs JDK >= 24 (apksigner only recognises the JDK's "ML-DSA" key) and build-tools 37.0.0 apksigner.
# Keys and lineages live in C:/Users/markl/.claude/secrets (never in this repo):
#   adriz_release.jks (K0)  +  pqc/phoenix_citizen/apk_hybrid.p12 + lineage_k0_{classical,mldsa87}.bin
# v4 is off: hybrid signing is not compatible with v4 (Play help 9842756).
set -euo pipefail
IN="$1"; OUT="$2"
JAVA="${JDK25:-/d/pqc_work/android/jdk25/jdk-25.0.5.1+2}/bin/java"
APKSIGNER="${APKSIGNER_JAR:-/d/pqc_work/android/bt37/lib/apksigner.jar}"
SEC="C:/Users/markl/.claude/secrets"
H="$SEC/pqc/phoenix_citizen"
KP="$(dirname "$0")/../keystore.properties"
export K0P="$(grep '^storePassword' "$KP" | cut -d= -f2-)"
export K0K="$(grep '^keyPassword' "$KP" | cut -d= -f2-)"
export P1="$(grep '^storePassword' "$H/apk_hybrid.properties" | cut -d= -f2-)"
"$JAVA" --enable-native-access=ALL-UNNAMED -jar "$APKSIGNER" sign \
  --min-sdk-version 26 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false \
  --ks "$SEC/adriz_release.jks" --ks-key-alias adriz --ks-pass env:K0P --key-pass env:K0K \
  --next-signer --ks "$H/apk_hybrid.p12" --ks-key-alias adriz-v32-classical --ks-pass env:P1 \
      --hybrid-signer-role classical --signer-lineage "$H/lineage_k0_classical.bin" \
  --next-signer --ks "$H/apk_hybrid.p12" --ks-key-alias adriz-v32-mldsa87 --ks-pass env:P1 \
      --hybrid-signer-role pqc --signer-lineage "$H/lineage_k0_mldsa87.bin" \
  --out "$OUT" "$IN" 2>&1 | grep -v -E '^WARNING' || true
test -s "$OUT"
