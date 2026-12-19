#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${EXOLEAF_API_CLASSPATH:?Set EXOLEAF_API_CLASSPATH to the ExoLeaf leaf-api JAR and API dependencies}"
mkdir -p build/classes
mapfile -t sources < <(find src/main/java -name '*.java' -print | sort)
javac --release 25 -cp "$EXOLEAF_API_CLASSPATH" -d build/classes "${sources[@]}"
jar --create --file build/ObservableBridge.jar -C build/classes . -C src/main/resources .
