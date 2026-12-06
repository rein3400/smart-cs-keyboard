#!/usr/bin/env bash
set -euo pipefail

if [[ "${DATABASE_URL:-}" == postgresql* ]]; then
  echo "[entrypoint] Running Alembic migrations on PostgreSQL..."
  alembic upgrade head
fi

exec uvicorn app.main:app \
  --host 0.0.0.0 \
  --port "${PORT:-8000}" \
  --proxy-headers \
  --forwarded-allow-ips="*"
