#!/bin/sh
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir out
javac -d out src/branchproof/*.java test/branchproof/*.java
cp src/branchproof/report.html out/branchproof/
java -cp out branchproof.Tests
