---
description: Suggest which ready issues to start next, with model and effort for each (read-only)
argument-hint: "[number of sessions, default 3]"
---

Plan the next round of parallel sessions. Read-only: do not change issues, branches or files.

1. Gather, with the REST API (GraphQL, which `gh issue list` and `gh pr list` use, is unavailable in cloud
   sessions):
   - open issues: `gh api --paginate "repos/{owner}/{repo}/issues?state=open&per_page=100" --jq '.[] | select(.pull_request | not) | {number, title, labels: [.labels[].name], milestone: .milestone.title, body}'`
   - open milestones: `gh api --paginate "repos/{owner}/{repo}/milestones?state=open&per_page=100" --jq '.[] | {number, title, due_on}'`.
     The **current milestone** is the one with the earliest `due_on`; milestones with no due date come after every
     dated one (sort them yourself: the API's own due-date order can list undated ones first). None open means there
     is no current milestone.
   - the current milestone's open and closed issue counts, issues only (the milestone's own `open_issues` and
     `closed_issues` include PRs): `gh api --paginate "repos/{owner}/{repo}/issues?milestone=<number>&state=all&per_page=100" --jq '.[] | select(.pull_request | not) | .state' | sort | uniq -c`
   - open PRs: `gh api --paginate "repos/{owner}/{repo}/pulls?state=open&per_page=100" --jq '.[] | {number, title, head: .head.ref, body}'`
   - merged PRs: `gh api --paginate "search/issues?q=repo:{owner}/{repo}+is:pr+is:merged&per_page=100" --jq '.items[] | {number, title, closed_at, body}'`;
     use the 20 with the latest `closed_at` (a merged PR's merge time).
   - classify each number in a "Blocked by" section with `gh api repos/{owner}/{repo}/issues/<n> --jq '{state, pr: (.pull_request != null), merged_at: .pull_request.merged_at}'`
     (the issues endpoint answers for PRs too). It is **satisfied** only if it is an issue that is closed, or a PR
     whose `merged_at` is set. It is **pending** if it is an open issue or an open PR, and **dead** if it is a PR
     closed without merging (its change never reached `main`). Do not infer a blocker's state from its absence in
     the open lists: a PR closed without merging is absent too.
2. An issue is **ready** when every blocker in its "Blocked by" section is satisfied, no open PR already closes it,
   and it does not have the `deferred` label. Never offer a `deferred` issue, and leave it out of the "left out" line
   too. Never offer an issue with a dead blocker either: list it on its own line (step 4).
3. Choose as many ready issues as the number of sessions given ("$ARGUMENTS"; 3 if empty) that can run at the same time without touching the same files. Never
   pick two that both add migrations, or two that change the same large file (such as the importer's `Stager.java`).
   Choose ready issues in the current milestone first; fill the remaining sessions from other ready issues only when
   the milestone has too few that can run together. Within each group, prefer issues that unblock the most other
   issues.
4. For each, suggest a model and effort: the issue's `model:` label if it has one; otherwise `opus` for the data
   model, import mapping, money arithmetic, the register grid or anything ambiguous, and `sonnet` for
   well-specified endpoints, screens and tests. Effort: high for opus issues, medium otherwise, low for
   mechanical changes.

Output a line naming the current milestone with its open and closed issue counts (or "No open milestone"). Then a
table: issue, title, milestone, stream, model, effort, why now. Then one line each for: issues blocked only by an
open PR (merge it to unblock them), issues blocked by a PR closed without merging (the blocker needs a new PR, or the
"Blocked by" section needs updating), and ready issues left out and why (say when a current-milestone issue was left
out). Nothing else.
