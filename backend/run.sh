#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
java --add-modules jdk.httpserver backend/PowerCutServer.java
