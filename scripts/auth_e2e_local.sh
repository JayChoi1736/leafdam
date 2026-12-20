#!/usr/bin/env bash
# The account flow alone against the running local Supabase (AuthLocalSupabaseTest, docs/auth-client.md).
# Same requirements and settings as scripts/e2e_local.sh, which runs every local-server class.
set -euo pipefail
exec "$(dirname "$0")/e2e_local.sh" AuthLocalSupabaseTest
