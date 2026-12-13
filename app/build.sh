#!/usr/bin/env bash
# Build and test the app with the project's own Gradle JVM settings.
#
#   app/build.sh testDebugUnitTest assembleDebug
#   cockpit resources run --profile local-small -- app/build.sh testDebugUnitTest assembleDebug   # on bjslab
#
# Gradle takes org.gradle.jvmargs from ~/.gradle/gradle.properties before the project's
# gradle.properties, and bjslab's sets -Xmx2g, which got a cold build killed in the 2 GiB job slot.
# A -D on the command line wins over both, so this passes the project's value, read from
# app/gradle.properties so it is written down once.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
jvmargs="$(sed -n 's/^org.gradle.jvmargs=//p' "$here/gradle.properties")"
[ -n "$jvmargs" ] || { echo "no org.gradle.jvmargs in $here/gradle.properties" >&2; exit 1; }
cd "$here"
exec ./gradlew --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=$jvmargs" "$@"
