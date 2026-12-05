---
description: Suggest which ready issues to start next, with model and effort for each (read-only)
argument-hint: "[number of sessions, default 3]"
---

Plan the next round of parallel sessions. Read-only: do not change issues, branches or files.

1. Gather, with the REST API (GraphQL, which `gh issue list` and `gh pr list` use, is unavailable in cloud
   sessions):
   - open issues: `gh api --paginate "repos/{owner}/{repo}/issues?state=open&per_page=100" --jq '.[] | select(.pull_request | not) | {number, title, labels: [.labels[].name], body}'`
   - open PRs: `gh api --paginate "repos/{owner}/{repo}/pulls?state=open&per_page=100" --jq '.[] | {number, title, head: .head.ref, body}'`
   - merged PRs: `gh api --paginate "search/issues?q=repo:{owner}/{repo}+is:pr+is:merged&per_page=100" --jq '.items[] | {number, title, closed_at, body}'`;
     use the 20 with the latest `closed_at` (a merged PR's merge time).
   - a blocker missing from the open list is closed; check one with `gh api repos/{owner}/{repo}/issues/<n> --jq .state`.
2. An issue is **ready** when every issue in its "Blocked by" section is closed, no open PR already closes it, and it
   does not have the `deferred` label. Never offer a `deferred` issue, and leave it out of the "left out" line too.
3. Choose as many ready issues as the number of sessions given ("$ARGUMENTS"; 3 if empty) that can run at the same time without touching the same files. Never
   pick two that both add migrations, or two that change the same large file (such as the importer's `Stager.java`). Prefer issues that unblock the most other issues.
4. For each, suggest a model and effort: the issue's `model:` label if it has one; otherwise `opus` for the data
   model, import mapping, money arithmetic, the register grid or anything ambiguous, and `sonnet` for
   well-specified endpoints, screens and tests. Effort: high for opus issues, medium otherwise, low for
   mechanical changes.

Output a table: issue, title, stream, model, effort, why now. Then one line each for: issues blocked only by an
open PR (merge it to unblock them), and ready issues left out and why. Nothing else.
