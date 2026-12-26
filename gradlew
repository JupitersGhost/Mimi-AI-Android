#!/bin/sh
set -eu
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
JAR="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"
URL="https://raw.githubusercontent.com/gradle/gradle/v8.9.0/gradle/wrapper/gradle-wrapper.jar"
SHA="498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17"
if [ ! -f "$JAR" ]; then
  echo "Gradle wrapper JAR not bundled; fetching official Gradle 8.9 wrapper..."
  command -v curl >/dev/null 2>&1 || { echo "curl is required for first wrapper bootstrap." >&2; exit 1; }
  TMP="$JAR.tmp"
  mkdir -p "$(dirname "$JAR")"
  curl -fL "$URL" -o "$TMP"
  printf '%s  %s\n' "$SHA" "$TMP" | sha256sum -c -
  mv "$TMP" "$JAR"
fi
exec java -Dorg.gradle.appname=gradlew -classpath "$JAR" org.gradle.wrapper.GradleWrapperMain "$@"
