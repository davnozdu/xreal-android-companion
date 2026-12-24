#!/bin/sh
# Plain-Java tests. PORTAL_PORT=n also runs the file test against an xreal-portal on this
# computer that has no password yet and serves an empty, separately mounted folder.
set -eu
cd "$(dirname "$0")/.."
java=${JAVA_HOME:+$JAVA_HOME/bin/}
mkdir -p build/tests
s=src/org/xrealstream
"${java}javac" -encoding UTF-8 -d build/tests $s/PadPacket.java $s/FileNames.java $s/PortalHttp.java tests/PadPacketTest.java tests/PortalHttpTest.java
"${java}java" -cp build/tests org.xrealstream.PadPacketTest
[ -z "${PORTAL_PORT:-}" ] || "${java}java" -cp build/tests org.xrealstream.PortalHttpTest "$PORTAL_PORT"
