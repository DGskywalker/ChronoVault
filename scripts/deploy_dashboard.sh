#!/usr/bin/env bash
# Builds and deploys the static dashboard to Vercel.
# Prerequisite: run `vercel login` yourself first. This script never logs in for you.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
command -v vercel >/dev/null || { echo "vercel CLI not found: npm i -g vercel" >&2; exit 1; }
vercel whoami >/dev/null 2>&1 || { echo "not logged in: run 'vercel login' first" >&2; exit 1; }
"$ROOT/.venv/bin/python" "$ROOT/scripts/export_dashboard.py"
cd "$ROOT/dashboard"
vercel --prod
echo "Deployed. Put the URL in the README with: CHRONOVAULT_DASHBOARD_URL=<url> make readme"
