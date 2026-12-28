#!/usr/bin/env bash
# Builds the simulation and packs OwnershipNodeMain with all it needs into
# simulation/target/ownership-nodes.tar.gz, for a machine that has only Java 25.
# See simulation/doc/OWNERSHIP_NODES.md.
set -euo pipefail

SIM_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET="$SIM_DIR/target"
BUNDLE="$TARGET/ownership-nodes"

# One reactor run, so that the bundle has this tree's modules and not those last installed. The directory is relative:
# each module gets its own, and only the simulation's is used.
rm -rf "$BUNDLE" "$TARGET/ownership-nodes-lib"
"$SIM_DIR/../mvnw" -B -f "$SIM_DIR/../pom.xml" -pl simulation -am -DskipTests package \
    dependency:copy-dependencies -DincludeScope=test -DoutputDirectory=target/ownership-nodes-lib

mkdir -p "$BUNDLE"
mv "$TARGET/ownership-nodes-lib" "$BUNDLE/lib"
cp -R "$TARGET/classes" "$TARGET/test-classes" "$BUNDLE/"
cp "$SIM_DIR/scripts/ownership-node" "$SIM_DIR/scripts/ownership-node-logback.xml" "$BUNDLE/"
tar -czf "$TARGET/ownership-nodes.tar.gz" -C "$TARGET" ownership-nodes
echo "$TARGET/ownership-nodes.tar.gz"
