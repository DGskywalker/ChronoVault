#!/usr/bin/env bash
# Starts a local MinIO on :9100 (console :9101) using the native binary (`brew install minio`).
# Used when the MinIO container image cannot be pulled (unauthenticated pulls of minio/minio are
# refused as of 2026). Data lives in ./data/minio.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[[ -f "$ROOT/.env" ]] && set -a && . "$ROOT/.env" && set +a
mkdir -p "$ROOT/data/minio"
export MINIO_ROOT_USER="${AWS_ACCESS_KEY_ID:-chronovault}"
export MINIO_ROOT_PASSWORD="${AWS_SECRET_ACCESS_KEY:-chronovault-dev-secret}"
exec minio server "$ROOT/data/minio" --address :9100 --console-address :9101
