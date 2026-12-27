#!/bin/sh
set -eu
cd "$(dirname "$0")"
ROOT=$(cd ../.. && pwd)
JAVAC=${JAVAC:-}
D8=${D8:-}
ANDROID_JAR=${ANDROID_JAR:-}
if [ -z "$JAVAC" ]; then
  if [ -x "$HOME/.local/jdk17/bin/javac" ]; then
    JAVAC="$HOME/.local/jdk17/bin/javac"
  else
    JAVAC=$(command -v javac || true)
  fi
fi
if [ -z "$D8" ]; then
  if [ -x "$HOME/.local/android-sdk/build-tools/36.0.0/d8" ]; then
    D8="$HOME/.local/android-sdk/build-tools/36.0.0/d8"
  elif [ -x "$HOME/.local/android-sdk/build-tools/35.0.0/d8" ]; then
    D8="$HOME/.local/android-sdk/build-tools/35.0.0/d8"
  else
    D8=$(command -v d8 || true)
  fi
fi
if [ -z "$ANDROID_JAR" ]; then
  for candidate in \
    "$HOME/.local/android-sdk/platforms/android-36/android.jar" \
    "$HOME/.local/android-sdk/platforms/android-35/android.jar"; do
    if [ -f "$candidate" ]; then
      ANDROID_JAR="$candidate"
      break
    fi
  done
fi
if [ -z "$JAVAC" ] || [ -z "$D8" ] || [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
  echo "workspace helper build needs javac, d8 and android.jar" >&2
  exit 1
fi

if [ -x "$(dirname "$JAVAC")/java" ]; then
  PATH="$(dirname "$JAVAC"):$PATH"
  export PATH
fi
rm -rf build
mkdir -p build/classes
"$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR" \
  -d build/classes $(find src -name '*.java' | sort)
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output build/vokit-workspace.jar \
  $(find build/classes -name '*.class' | sort)
mkdir -p "$ROOT/build"
cp build/vokit-workspace.jar "$ROOT/build/vokit-workspace.jar"
echo "built build/vokit-workspace.jar"
