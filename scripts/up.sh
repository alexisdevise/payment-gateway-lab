#!/usr/bin/env bash
# PostgreSQL + the API with docker compose, then follow the app logs (Ctrl+C stops following, not the stack).
set -euo pipefail
cd "$(dirname "$0")/.."

docker compose up -d --build
docker compose logs -f app
