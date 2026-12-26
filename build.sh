#!/bin/sh
# Builds branchproof.jar with nothing but a JDK (17 or newer).
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir out
javac -encoding UTF-8 --release 17 -Xlint:all,-serial -d out src/branchproof/*.java
cp src/branchproof/report.html out/branchproof/
jar --create --file branchproof.jar --main-class branchproof.Main -C out .
rm -rf out
echo "built branchproof.jar"
