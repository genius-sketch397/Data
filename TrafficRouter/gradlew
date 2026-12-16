#!/bin/sh
# Gradle wrapper bootstrap for TrafficRouter.
# The wrapper JAR is generated in CI by the build workflow.
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ ! -f "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" ]; then
  echo "Gradle wrapper JAR is missing. Run 'gradle wrapper --gradle-version 8.7' first." >&2
  exit 1
fi
exec java -classpath "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"
