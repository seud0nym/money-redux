---
description: Work one GitHub issue end to end - branch, tests, implementation, checks, PR
argument-hint: <issue number>
---

Work issue #$ARGUMENTS end to end. One issue, one branch, one small PR.

1. **Read.** `gh api repos/{owner}/{repo}/issues/$ARGUMENTS --jq '{number, title, state, labels: [.labels[].name], body}'`
   (REST; `gh issue view` uses GraphQL, which is unavailable in cloud sessions). Read `CLAUDE.md` and the files
   the issue names. If an issue in "Blocked by" is still open, stop and say so. If the acceptance criteria are unclear, ask before writing code.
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
8. **Answer the reviews, until there are none left.** Repeat this round, at most 4 times:
   1. Note the PR's head commit (`gh api repos/{owner}/{repo}/pulls/<pr> --jq .head.sha`). Wait up to 10 minutes,
      checking every minute or two, until CodeRabbit's check on that commit has finished:
      `gh api repos/{owner}/{repo}/commits/<head>/check-runs --jq '.check_runs[] | select(.name == "CodeRabbit") | "\(.status) \(.conclusion)"'`.
      `completed success` means the review of the head is complete: CodeRabbit posts its review (or nothing, for a
      clean review) before it completes the check. Do not judge from the summary comment: it can name the head
      while its review is still running. CodeRabbit reviews each push by itself, but pauses after several commits
      on one PR ("Reviews paused" in its summary comment). If it has paused, if the check completes with any other
      conclusion, or if no CodeRabbit check exists on the head after 5 minutes, post `@coderabbitai review` once
      and wait again. If that still does not give `completed success`, the head is not reviewed: still answer the
      comments already there (steps 2 to 4), then end the loop and report the head as awaiting CodeRabbit's
      review, not as clean.
   2. Collect what is new since the last round: the review bodies from `.../reviews` (CodeRabbit puts nitpicks
      and comments outside the diff there), `gh api --paginate repos/{owner}/{repo}/pulls/<pr>/comments` and
      `.../issues/<pr>/comments`, from CodeRabbit, Codex (if the user has triggered it) or anyone else. In a
      cloud session, `gh api repos/{owner}/{repo}/pulls/<pr>/ccr/review_threads` lists the unresolved threads.
   3. If nothing new needs an answer, stop. The PR is clean only if CodeRabbit's check on the head is
      `completed success`; otherwise report the head as awaiting CodeRabbit's review.
   4. For each comment: fix it (inside the issue's scope) or decline it with a reason. Decline comments outside
      the issue's scope (suggest a follow-up issue instead), and edge cases the code or command cannot reach
      (say why). If anything was fixed, re-run step 5's checks and push the fixes as one commit. Reply to every
      comment, fixed or declined, saying what was done, and resolve its thread where the session can (in a cloud
      session, `gh api -X POST repos/{owner}/{repo}/pulls/<pr>/ccr/comments/<comment id>/resolve`).
   5. If nothing was pushed, stop: there is no new commit to review. Otherwise start the next round.

   Stop early, and say so in the report, if a round brings only new comments on the previous round's fixes that
   are nitpicks, or the same point again. No review within the wait is not a failure; say so in the report.
9. **Report** in a few lines: the PR link, what changed, the check results, the review comments (by reviewer) and
   what was done about each, whether the fix commit is still awaiting review, and any suggested follow-up issues.
   Then stop; the user reviews and merges.
