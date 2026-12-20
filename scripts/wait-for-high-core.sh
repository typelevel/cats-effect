#!/usr/bin/env bash

set -euo pipefail
IFS=$'\n\t'

run_id=$(gh run list --workflow high-core.yml --event push \
  --branch "$GITHUB_REF_NAME" --commit "$GITHUB_SHA" \
  --limit 1 --json databaseId --jq '.[0].databaseId // empty')

if [[ -z "$run_id" ]]; then
  echo "::error::No high-core run found for $GITHUB_REF_NAME at $GITHUB_SHA"
  exit 1
fi

exec gh run watch "$run_id" --exit-status --interval 30 --compact
