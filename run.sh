#!/bin/sh
mkdir -p out
javac -cp "lib/*" -d out *.java || exit 1
java -cp "out:lib/*" Main "$@"
