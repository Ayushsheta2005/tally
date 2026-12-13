#!/usr/bin/env bash
# Start a local PostgreSQL 17 for development and tests (no Docker).
# Data lives under .local/pg; it listens on 127.0.0.1:55440.
set -euo pipefail
export LC_ALL="${LC_ALL:-en_US.UTF-8}" LANG="${LANG:-en_US.UTF-8}"
cd "$(dirname "$0")/.."
PGBIN="${PGBIN:-$(brew --prefix postgresql@17 2>/dev/null)/bin}"
PORT="${TALLY_PG_PORT:-55440}"
DATA=.local/pg
mkdir -p .local
if [ ! -f "$DATA/PG_VERSION" ]; then
  "$PGBIN/initdb" -D "$DATA" -U postgres --auth=trust -E UTF8 >/dev/null
  {
    echo "max_connections = 300"
    echo "shared_buffers = 256MB"
    echo "fsync = on"
    echo "synchronous_commit = on"
  } >> "$DATA/postgresql.conf"
fi
if "$PGBIN/pg_ctl" -D "$DATA" status >/dev/null 2>&1; then
  echo "postgres already running on :$PORT"
else
  "$PGBIN/pg_ctl" -D "$DATA" -l .local/pg.log -o "-p $PORT -k /tmp -c listen_addresses=127.0.0.1" -w start >/dev/null
  echo "postgres started on :$PORT"
fi
"$PGBIN/psql" -h 127.0.0.1 -p "$PORT" -U postgres -tc "select 1 from pg_database where datname='tally'" | grep -q 1 \
  || "$PGBIN/createdb" -h 127.0.0.1 -p "$PORT" -U postgres tally
