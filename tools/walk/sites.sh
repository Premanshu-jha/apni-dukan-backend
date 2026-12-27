#!/bin/bash
# The three sites; "2" takes the second builds, where there is one
R=${ROOT:?}; OUT=${OUT:?}; i=5301
for a in customer partner admin; do d=$a$1; [ -d "$R/$d" ] || d=$a; (cd "$R/$d"; nohup npx vite preview --port $i --strictPort >> "$OUT/$a.log" 2>&1 < /dev/null &); i=$((i+1)); done; exit 0
