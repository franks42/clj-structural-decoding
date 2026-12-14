#!/bin/zsh
# Experiment oMLX server: 909f3e61 build (PR #6108 head on main 5872dbca), port 8125,
# own base path ~/.omlx-exp (never touches ~/.omlx or ~/.omlx-dev).
# Serves the original Qwen4 (from ~/.omlx/models, read-only) and the cljdelim clone
# (from ~/.omlx-exp/models).
#
# usage: scripts/exp-server.sh start|stop|status
set -u
PORT=8125
SRC=$HOME/Development/omlx-909f3e61
BASE=$HOME/.omlx-exp
LOG=$BASE/logs/exp-server.out
DIRS=$HOME/.omlx/models,$BASE/models

listener() { lsof -tnP -iTCP:$PORT -sTCP:LISTEN 2>/dev/null }

case ${1:-status} in
  start)
    [ -n "$(listener)" ] && { echo "already listening on $PORT (pid $(listener))"; exit 0; }
    mkdir -p $BASE/logs
    cd $SRC && nohup ./.venv/bin/omlx serve --host 127.0.0.1 --port $PORT \
      --base-path $BASE --model-dir $DIRS >> $LOG 2>&1 < /dev/null &!
    for i in {1..120}; do curl -sf -m2 http://127.0.0.1:$PORT/health >/dev/null && break; sleep 1; done
    curl -s -m2 http://127.0.0.1:$PORT/health; echo; echo "log: $LOG" ;;
  stop)
    P=$(listener); [ -z "$P" ] && { echo "nothing on $PORT"; exit 0; }
    kill $P; for i in {1..60}; do kill -0 $P 2>/dev/null || break; sleep 1; done
    echo "stopped pid $P" ;;
  status)
    P=$(listener); echo "port $PORT: ${P:-not listening}"
    [ -n "$P" ] && curl -s -m2 http://127.0.0.1:$PORT/health; echo ;;
esac
