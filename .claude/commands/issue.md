---
description: Work one GitHub issue end to end - branch, tests, implementation, checks, PR
argument-hint: <issue number>
---

Work issue #$ARGUMENTS end to end. One issue, one branch, one small PR.

1. **Read.** `gh issue view $ARGUMENTS`. Read `CLAUDE.md` and the files the issue names. If an issue in
   "Blocked by" is still open, stop and say so. If the acceptance criteria are unclear, ask before writing code.
2. **Branch.** `git fetch origin && git switch -c issue-$ARGUMENTS-<short-slug> origin/main`.
3. **Tests first.** For a feature with clear acceptance criteria, use the test-writer agent. For a small fix,
   write the test yourself.
4. **Implement** the smallest change that meets the acceptance criteria. Keep to the issue's scope; note anything
   else you find as a suggested new issue instead of doing it.
5. **Check.**
   - test-runner agent: everything must pass.
   - privacy-auditor agent on the diff: fix everything it reports.
   - schema-steward agent if any migration, table, column or the staging schema changed: fix everything it reports.
6. **Commit and PR.** Commit with a message that says what changed and why. Push the branch, then open the PR
   with the PR template completed and `Closes #$ARGUMENTS`. Use the REST API, which works in local and cloud
   sessions alike: `gh api repos/{owner}/{repo}/pulls -f title=... -f head=<branch> -f base=main -f body=...`.
7. **Request a review.** CodeRabbit is triggered by a comment while the repo has under 10 stars:
   `gh api repos/{owner}/{repo}/issues/<pr>/comments -f body="@coderabbitai review"`. Codex is triggered by the
   user, not by this command.
8. **Answer the review.** Wait up to 10 minutes, checking every minute or two with
   `gh api --paginate repos/{owner}/{repo}/pulls/<pr>/reviews`. CodeRabbit has answered when a review by
   `coderabbitai[bot]` appears there; its "Review triggered" comment is only an acknowledgement. Then read all its
   comments with `gh api --paginate repos/{owner}/{repo}/pulls/<pr>/comments` (and `.../issues/<pr>/comments`).
   For each: fix it (inside the issue's scope, re-run step 5's checks, push) or reply on the PR saying why not.
   No review in time is not a failure; say so in the report.
9. **Report** in a few lines: the PR link, what changed, the check results, the review comments and what was
   done about each, and any suggested follow-up issues. Then stop; the user reviews and merges.
