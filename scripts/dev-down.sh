#!/usr/bin/env bash
set -euo pipefail
export LC_ALL="${LC_ALL:-en_US.UTF-8}" LANG="${LANG:-en_US.UTF-8}"
cd "$(dirname "$0")/.."
PGBIN="${PGBIN:-$(brew --prefix postgresql@17 2>/dev/null)/bin}"
"$PGBIN/pg_ctl" -D .local/pg -m fast stop || true
