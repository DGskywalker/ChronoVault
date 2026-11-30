#!/usr/bin/env bash
# Source this to use the project-local toolchain when present.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)"
if [ -d "$ROOT/.tools" ]; then
  JDK=$(ls -d "$ROOT"/.tools/jdk-21*/Contents/Home 2>/dev/null | head -1)
  [ -z "$JDK" ] && JDK=$(ls -d "$ROOT"/.tools/jdk-21* 2>/dev/null | head -1)
  [ -n "$JDK" ] && export JAVA_HOME="$JDK"
  MVN=$(ls -d "$ROOT"/.tools/apache-maven-* 2>/dev/null | head -1)
  [ -n "$MVN" ] && export PATH="$MVN/bin:$PATH"
fi
[ -n "$JAVA_HOME" ] && export PATH="$JAVA_HOME/bin:$PATH"
[ -d "$ROOT/.venv" ] && export PATH="$ROOT/.venv/bin:$PATH"
export CHRONOVAULT_ROOT="$ROOT"
