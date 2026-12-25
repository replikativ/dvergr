#!/bin/sh
# Build the memory meter for Linux into resources/dvergr/native. Needs Docker and a JDK in JAVA_HOME.
# dvergr.runtime.memory-test fails when the libraries are older than meter.c.
set -e
cd "$(dirname "$0")"
sum=$(sha256sum meter.c | cut -d' ' -f1)
exec docker run --rm -v "$PWD:/s:ro" -v "$JAVA_HOME/include:/jni:ro" -v "$PWD/../../resources/dvergr/native:/out" debian:trixie-slim sh -ec "
  apt-get -qq update >/dev/null; apt-get -qq install -y gcc libc6-dev gcc-aarch64-linux-gnu libc6-dev-arm64-cross >/dev/null 2>&1
  for a in x86_64 aarch64; do
    \$a-linux-gnu-gcc -O2 -Wall -Werror -shared -fPIC -fvisibility=hidden -nostdlib -s -DSOURCE='\"$sum\"' -I/jni -I/jni/linux /s/meter.c -o /out/libdvergr-memory-linux-\$a.so
  done
  chown $(id -u):$(id -g) /out/*.so"
