#!/bin/bash
# The three sites; "2" takes the second builds of the customer and partner app
R=${ROOT:?}; OUT=${OUT:?}; i=5301
for a in customer$1 partner$1 admin; do (cd "$R/$a"; nohup npx vite preview --port $i --strictPort >> "$OUT/$a.log" 2>&1 < /dev/null &); i=$((i+1)); done; exit 0
