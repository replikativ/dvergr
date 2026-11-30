#!/usr/bin/env bash
set -euo pipefail
export JAVA_CMD=/usr/lib/jvm/java-25-openjdk-amd64/bin/java
while ! awk '/MemAvailable:/ {exit !($2 >= 6291456)}' /proc/meminfo; do
  sleep 10
done
exec clojure -Srepro -J-Xmx1g "$@"
