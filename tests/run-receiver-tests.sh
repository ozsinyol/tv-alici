#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
lib="${NANOHTTPD_JAR:-}"
if [[ -z "$lib" ]]; then
  lib="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.nanohttpd/nanohttpd/2.3.1" -name nanohttpd-2.3.1.jar -print -quit)"
fi
[[ -f "$lib" ]] || { echo 'Set NANOHTTPD_JAR to nanohttpd-2.3.1.jar' >&2; exit 1; }
: "${JSON_JAR:?Set JSON_JAR to org.json json-20240303.jar}"
lib="$lib:$JSON_JAR"
src=app/src/main/java/com/example/tvalici
kotlinc -classpath "$lib" "$src"/{MediaShelf,AirPlayNetwork,DlnaProtocol,DlnaRenderer,SyncSettings}.kt tests/*.kt -include-runtime -d "$out/test.jar"
for test in MediaShelfTest MirrorPresetTest AirPlayNetworkTest DlnaTest; do
  java -cp "$out/test.jar:$lib" "com.example.tvalici.${test}Kt"
done
