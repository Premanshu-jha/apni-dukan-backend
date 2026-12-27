#!/bin/bash
# Changes one side while the test is running: server | apps | back
cd "$(dirname "$0")"; R=${ROOT:?}
stop() { pkill -f "$1" || true; for i in $(seq 60); do pgrep -f "$1" >/dev/null || return 0; sleep .5; done; pkill -9 -f "$1"; sleep 1; }
case $1 in
  server) stop SNAPSHOT.jar; bash server.sh backend2;;
  policy) stop SNAPSHOT.jar; bash server.sh backend;;
  back) stop SNAPSHOT.jar; bash server.sh backend;;
  apps1) stop 'vite preview'; bash sites.sh; sleep 5; curl -fsS localhost:5302 >/dev/null && curl -fsS localhost:5301 >/dev/null;;
  apps) stop 'vite preview'; bash sites.sh 2; sleep 5; curl -fsS localhost:5302 >/dev/null && curl -fsS localhost:5301 >/dev/null;;
esac
