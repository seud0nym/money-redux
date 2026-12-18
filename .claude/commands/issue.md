---
description: Work one GitHub issue end to end - branch, tests, implementation, checks, PR
argument-hint: <issue number>
---

Work issue #$ARGUMENTS end to end. One issue, one branch, one small PR.

1. **Read.** `gh api repos/{owner}/{repo}/issues/$ARGUMENTS --jq '{number, title, state, labels: [.labels[].name], milestone: .milestone.title, body}'`
   (REST; `gh issue view` uses GraphQL, which is unavailable in cloud sessions). Read `CLAUDE.md` and the files
   the issue names. If an issue in "Blocked by" is still open, stop and say so. If the acceptance criteria are unclear, ask before writing code.
2. **Branch.** `git fetch origin && git switch -c issue-$ARGUMENTS-<short-slug> origin/main`.
3. **Tests first.** For a feature with clear acceptance criteria, use the test-writer agent. For a small fix,
   write the test yourself.
4. **Implement** the smallest change that meets the acceptance criteria. Keep to the issue's scope; record anything
   else you find (a bug, a gap, a decision that needs the user) as a follow-up issue (step 9) instead of doing it.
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
   3. If nothing new needs an answer, stop. If CodeRabbit's check on the head is not `completed success`,
      report the head as awaiting CodeRabbit's review. Call the PR clean only if that check succeeded and no
      accepted findings remain open.
   4. Decide each comment: fix it (inside the issue's scope) or decline it with a reason. Decline comments outside
      the issue's scope (create a follow-up issue for each, step 9, and link it in the reply), and edge cases the code or command cannot reach
      (say why). Resolve declined threads and threads from other reviewers as described below, where the
      session can (in a cloud session,
      `gh api -X POST repos/{owner}/{repo}/pulls/<pr>/ccr/comments/<comment id>/resolve`).
      - **All comments** (CodeRabbit, Codex, people): make the fixes yourself, inside the issue's scope.
        Reply to declined comments with the reason and resolve their threads where the session can.
        Apply the same fix-or-decline decision to other CodeRabbit findings in the review body (nitpicks and
        outside-diff comments), including a fix the user requests inside the issue's scope. Fix the ones you accept;
        the ones you decline go in the report (step 10), not into code.
      If anything changed, re-run step 5's checks on the result, fix what they report, and push your fixes as one
      commit. Only after the checks pass and the push succeeds, confirm each fix is on the PR, then reply describing
      the fix and resolve its thread where the session can. If checks, push, or confirmation fail, leave the affected
      threads open and report why.
   5. If nothing was pushed by you, stop: there is no new commit to review. Otherwise start the next
      round.

   Stop early, and say so in the report, if a round brings only new comments on the previous round's fixes that
   are nitpicks, or the same point again. No review within the wait is not a failure; say so in the report.
9. **Create follow-up issues.** Do not wait to be asked. For everything found while working this issue that is
   out of its scope and worth doing (out-of-scope review comments you declined, bugs or gaps you noticed, decisions
   left open, work you deliberately left out), create one issue each with the REST API:
   `gh api repos/{owner}/{repo}/issues -f title=... -f body=... -f "labels[]=stream:<stream>" -f "labels[]=model:<opus|sonnet>"`.
   - Search first (`gh api --paginate -X GET search/issues -f q='repo:<owner>/<repo> is:issue <keywords>'`, writing the
     real owner and repo into the query: `gh` fills `{owner}/{repo}` only in the endpoint, not inside a `-f` value)
     and skip duplicates; mention the existing open issue in the report instead. If the match is closed but the
     problem is still there (a regression), do not reopen it: create a new issue that links the closed one in
     `## Notes`, with its own acceptance criteria and `## Blocked by`, so the work has an open tracker.
   - Body, like the existing issues: `## What`, `## Acceptance criteria` (checkboxes), `## Blocked by` (issue numbers,
     or "none"; use the PR's number if it must merge first), `## Notes` (where in the code, and "Found while
     working #$ARGUMENTS (PR <n>)"). End with the Claude Code footer.
   - Labels: the stream and model that fit (see `CLAUDE.md`); add `question` for a decision the user must make.
     Never add `ready` or `deferred`; the user decides those.
   - Milestone: never set one; the user decides. If this issue has a milestone and a follow-up looks needed before
     that milestone can ship (a bug or gap in what this issue delivers), say so in the report (step 10).
   - Not for trivia you can fix inside the issue's scope, and not for vague hunches: only things you can state with
     acceptance criteria. Never put real data or file names in an issue.
10. **Report** in a few lines: the PR link, what changed, the check results, the review comments (by reviewer) and
    what was done about each (including review-body findings, every accepted finding that remains open and why, and
    CodeRabbit nitpicks and outside-diff comments), whether the fix commit is still awaiting review, and the follow-up
    issues created (number and title), marking any that look needed for this issue's milestone. Then stop; the user
    reviews and merges.
