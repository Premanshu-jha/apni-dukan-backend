#!/bin/bash
# Starts everything on this machine only: file store, backend (codes are written to its log, nothing is sent), the three sites
set -e; cd "$(dirname "$0")"; R=${ROOT:?}; export OUT=${OUT:-$PWD/out}; mkdir -p "$OUT"
nohup python3 store.py 59000 > "$OUT/store.log" 2>&1 &
[ -n "$WA" ] && { nohup python3 fake91.py 59100 > "$OUT/fake91.log" 2>&1 & }
bash sites.sh; bash server.sh backend
