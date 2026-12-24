#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
if command -v javac >/dev/null 2>&1; then
  compiler=(javac --release 17)
else
  # Some minimal OpenJDK runtimes contain jdk.compiler but omit the javac launcher.
  compiler=(java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17)
fi
"${compiler[@]}" -d "$out" \
  app/src/main/java/com/example/tvalici/MirrorPipeline.java \
  tests/MirrorPipelineTest.java
java -cp "$out" com.example.tvalici.MirrorPipelineTest
