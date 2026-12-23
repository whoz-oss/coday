#!/usr/bin/env bash
#
# Reports the failing tests of a validation job: annotations and step summary (through report-test-failures.py), then one
# sticky comment per job on the pull request, so that the failure can be read without opening a log of tens of thousands
# of lines. When a later run has no failing test, the comment is rewritten to say so, so it never shows a stale failure.
#
# Never fails the job: the test step has already decided the verdict.
#
# Usage: report-test-failures.sh <label> <jest|junit> <path>
# Inputs (environment): GH_TOKEN, GH_REPO, PR_NUMBER, PR_HEAD_SHA, POST_COMMENT ("true" to post: false for a fork,
# whose token cannot write).

set -uo pipefail

LABEL="${1:?label}"
KIND="${2:?kind}"
SOURCE="${3:?path}"
OUT="$(mktemp)"
rm -f "$OUT"

python3 "$(dirname "$0")/report-test-failures.py" "$LABEL" "$KIND" "$SOURCE" "$OUT" || true

if [ "${POST_COMMENT:-false}" != "true" ] || [ -z "${PR_NUMBER:-}" ]; then
  exit 0
fi

MARKER="<!-- ci-test-failures:${LABEL} -->"
EXISTING=$(gh api "repos/${GH_REPO}/issues/${PR_NUMBER}/comments" --paginate \
  --jq ".[] | select(.body | startswith(\"${MARKER}\")) | .id" 2>/dev/null | head -n1 || true)

if [ -f "$OUT" ]; then
  { echo "$MARKER"; cat "$OUT"; } > "${OUT}.body"
elif [ -n "$EXISTING" ]; then
  echo "${MARKER}"$'\n'"### ${LABEL}: no failing test was reported on \`${PR_HEAD_SHA:0:9}\`" > "${OUT}.body"
else
  exit 0
fi

if [ -n "$EXISTING" ]; then
  gh api -X PATCH "repos/${GH_REPO}/issues/comments/${EXISTING}" -F body=@"${OUT}.body" > /dev/null || true
else
  gh pr comment "$PR_NUMBER" --body-file "${OUT}.body" || true
fi
exit 0
