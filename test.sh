#!/bin/sh
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir out
javac -encoding UTF-8 -d out src/branchproof/*.java test/branchproof/*.java
cp src/branchproof/report.html out/branchproof/
java -cp out branchproof.Tests
if command -v node >/dev/null; then node --test test/flyway.test.js; else echo "node not found, skipped the action's tests"; fi
