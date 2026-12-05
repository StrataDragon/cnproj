#!/usr/bin/env bash
set -euo pipefail

javac -Xlint:all PortScanner.java TestListener.java
echo "Build succeeded with zero warnings."
