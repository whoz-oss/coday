#!/usr/bin/env bash
#
# Merge a validated work/<slug>/* PR into its workstream/<slug>/* target branch, but only
# when the PR opted in with the 'automerge' label.
#
# Shared by two entry points that converge on this single logic:
#   - .github/workflows/validate.yml           job automerge-to-target (after merge-gate)
#   - .github/workflows/automerge-on-label.yml job automerge-on-label  (label added later)
#
# Labels, state and head SHA are read LIVE from the API: the event payload of a workflow run is
# a snapshot taken when the run started and would miss a label added or removed since.
#
# Inputs (environment):
#   GH_TOKEN      token used for every gh call (RELEASE_PAT: a merge made with GITHUB_TOKEN would
#                 not trigger the downstream workflows)
#   GH_REPO       owner/repo
#   PR_NUMBER     pull request number
#   PR_HEAD_SHA   head SHA that was validated; the merge is pinned to it
#   BASE_REF      target branch (workstream/<slug>/<base>)
#   HEAD_REF      source branch (work/<slug>/...)

set -euo pipefail

: "${GH_TOKEN:?GH_TOKEN is required}"
: "${GH_REPO:?GH_REPO is required}"
: "${PR_NUMBER:?PR_NUMBER is required}"
: "${PR_HEAD_SHA:?PR_HEAD_SHA is required}"
: "${BASE_REF:?BASE_REF is required}"
: "${HEAD_REF:?HEAD_REF is required}"

PR_JSON=$(gh pr view "$PR_NUMBER" --json labels,state,isDraft,headRefOid)
LIVE_STATE=$(echo "$PR_JSON" | jq -r '.state')
LIVE_DRAFT=$(echo "$PR_JSON" | jq -r '.isDraft')
LIVE_HEAD=$(echo "$PR_JSON" | jq -r '.headRefOid')
HAS_LABEL=$(echo "$PR_JSON" | jq -r '[.labels[].name] | any(. == "automerge")')

if [ "$HAS_LABEL" != "true" ]; then
  echo "::notice::PR #${PR_NUMBER} has no 'automerge' label: not merging automatically."
  exit 0
fi

if [ "$LIVE_STATE" = "MERGED" ]; then
  echo "::notice::PR #${PR_NUMBER} is already merged: nothing to do."
  exit 0
fi

if [ "$LIVE_STATE" = "CLOSED" ] || [ "$LIVE_DRAFT" = "true" ]; then
  echo "::notice::PR #${PR_NUMBER} is closed or a draft (state=${LIVE_STATE}, draft=${LIVE_DRAFT}): not merging."
  exit 0
fi

if [ "$LIVE_HEAD" != "$PR_HEAD_SHA" ]; then
  echo "::notice::PR #${PR_NUMBER} head moved since validation (${LIVE_HEAD} != ${PR_HEAD_SHA}); the new push revalidates."
  exit 0
fi

# Cross-check the slug of head_ref against the slug of base_ref.
# A mismatch means a work/foo/* PR is targeting workstream/bar/* -- user error,
# do not merge it automatically.
SLUG=$(echo "$BASE_REF" | cut -d'/' -f2)
HEAD_SLUG=$(echo "$HEAD_REF" | cut -d'/' -f2)

if [ "$HEAD_SLUG" != "$SLUG" ]; then
  MSG="Slug mismatch: head branch '${HEAD_REF}' slug '${HEAD_SLUG}' does not"
  MSG="${MSG} match target branch '${BASE_REF}' slug '${SLUG}'."
  MSG="${MSG} This PR is targeting the wrong workstream branch."
  gh pr comment "$PR_NUMBER" \
    --body "Automerge skipped -- workstream slug mismatch. ${MSG}"
  echo "::error::${MSG}"
  exit 1
fi

# Enable auto-merge on the PR, pinned to the validated head SHA.
# If auto-merge cannot be enabled (e.g. the PR is already in a clean state, or
# auto-merge is disabled on the repository), fall back to an immediate merge.
echo "Merging PR #${PR_NUMBER} (${HEAD_REF} @ ${PR_HEAD_SHA}) into ${BASE_REF}..."

if gh pr merge "$PR_NUMBER" --auto --merge --match-head-commit "$PR_HEAD_SHA"; then
  echo "::notice::Auto-merge enabled (or PR merged) for #${PR_NUMBER} into ${BASE_REF}."
elif gh pr merge "$PR_NUMBER" --merge --match-head-commit "$PR_HEAD_SHA"; then
  echo "::notice::PR #${PR_NUMBER} merged into ${BASE_REF}."
else
  BODY="Automerge failed. The PR passed validation but could not be merged into ${BASE_REF}."
  BODY="${BODY} Likely causes: merge conflict with the target branch, unmet branch-protection requirements,"
  BODY="${BODY} or the head moved since validation. Rebase or merge ${BASE_REF} into this branch and push again."
  gh pr comment "$PR_NUMBER" --body "$BODY"
  echo "::error::Automerge failed. See PR comment."
  exit 1
fi
