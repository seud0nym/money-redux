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
   else you find (a bug, a gap, a decision that needs the user) as a follow-up issue (step 10) instead of doing it.
5. **Check.**
   - test-runner agent: everything must pass.
   - privacy-auditor agent on the diff: fix everything it reports.
   - schema-steward agent if any migration, table, column or the staging schema changed: fix everything it reports.
6. **Commit and PR.** Commit with a message that says what changed and why. Push the branch, then open the PR
   with the PR template completed and `Closes #$ARGUMENTS`. Use the REST API, which works in local and cloud
   sessions alike: `gh api repos/{owner}/{repo}/pulls -f title=... -f head=<branch> -f base=main -f body=...`.
7. **Wait for Greptile to reach 5/5.** Greptile reviews every push by itself; do not trigger it. CodeRabbit allows
   only one review an hour across all the user's repos, so it is requested once, in step 8, after Greptile is
   satisfied. Repeat this round, at most 4 times:
   1. Note the PR's head commit (`gh api repos/{owner}/{repo}/pulls/<pr> --jq .head.sha`). Wait up to 15 minutes,
      checking every minute or two, until Greptile's check on that commit has finished:
      `gh api repos/{owner}/{repo}/commits/<head>/check-runs --jq '.check_runs[] | select(.name == "Greptile Review") | "\(.status) \(.conclusion)"'`.
   2. Read Greptile's score from its summary in the PR body:
      `gh api repos/{owner}/{repo}/pulls/<pr> --jq .body | grep -oE 'greptile_confidence_score:[0-9]+|Last reviewed commit: \[[^]]*\]\([^)]*'`.
      The score counts only if the "Last reviewed commit" link ends in the head commit's sha; otherwise Greptile has
      not finished with the head, so keep waiting.
   3. Answer Greptile's new comments (`gh api --paginate repos/{owner}/{repo}/pulls/<pr>/comments` and
      `.../reviews`) as in step 9.3. If anything changed, push it as one commit and start the next round.
   4. Stop when the head shows 5/5 and no accepted finding is open: go to step 8. If the score stays below 5/5
      with nothing left to fix (every remaining comment declined with a reason), go to step 8 too and say so in the
      report. If Greptile gives no review within the wait, or the 4 rounds run out, do not request CodeRabbit:
      report the head as awaiting Greptile's review and stop.
8. **Request CodeRabbit's review, once.** CodeRabbit is triggered by a comment while the repo has under 10 stars,
   and does not review pushes by itself on this repo. First check the PR's comments for an earlier
   `@coderabbitai review`; if there is one, do not post another. Otherwise post it once:
   `gh api repos/{owner}/{repo}/issues/<pr>/comments -f body="@coderabbitai review"`. Never post it again on this
   PR, not after fix commits, a paused review or a failed check. Codex is triggered by the user, not by this command.
   Wait up to 20 minutes, checking every minute or two, for CodeRabbit's review of that head: a review from
   `coderabbitai[bot]` in `.../reviews` whose `commit_id` is the head, or its check on the head
   (`select(.name == "CodeRabbit")`) at `completed success` (a clean review may post nothing). Its check can stay
   in progress after the review is posted, so the review itself is enough. If CodeRabbit answers that it is
   rate-limited (the limit is shared with other repos and PRs, so this can happen on a first request), or nothing
   arrives within the wait, do not retry: report the PR as awaiting CodeRabbit's review
   and let the user re-request it.
9. **Answer the reviews, until there are none left.** Repeat this round, at most 4 times:
   1. Collect what is new since the last round: the review bodies from `.../reviews` (CodeRabbit puts nitpicks
      and comments outside the diff there), `gh api --paginate repos/{owner}/{repo}/pulls/<pr>/comments` and
      `.../issues/<pr>/comments`, from CodeRabbit, Greptile, Codex (if the user has triggered it) or anyone else.
      In a cloud session, `gh api repos/{owner}/{repo}/pulls/<pr>/ccr/review_threads` lists the unresolved threads.
   2. If nothing new needs an answer, stop.
   3. Decide each comment: fix it (inside the issue's scope) or decline it with a reason. Decline comments outside
      the issue's scope (create a follow-up issue for each, step 10, and link it in the reply), and edge cases the
      code or command cannot reach (say why). Make the fixes yourself, for every reviewer (CodeRabbit, Greptile,
      Codex, people). Apply the same fix-or-decline decision to CodeRabbit's findings in the review body (nitpicks,
      outside-diff and architecture findings), including a fix the user requests inside the issue's scope. Fix the
      ones you accept; the ones you decline go in the report (step 11), not into code.
      If anything changed, re-run step 5's checks on the result, fix what they report, and push your fixes as one
      commit. Only after the checks pass and the push succeeds, confirm each fix is on the PR, then reply describing
      the fix and resolve its thread where the session can (in a cloud session,
      `gh api -X POST repos/{owner}/{repo}/pulls/<pr>/ccr/comments/<comment id>/resolve`). Reply to declined
      comments with the reason and resolve their threads the same way. If checks, push, or confirmation fail, leave
      the affected threads open and report why.
   4. If nothing was pushed by you, stop: there is no new commit to review. Otherwise **do not request CodeRabbit
      again**: wait for Greptile only, as in steps 7.1 and 7.2, until it has reviewed the new head, then start the
      next round with Greptile's new comments. CodeRabbit does not review these fix commits; that is expected.

   Stop early, and say so in the report, if a round brings only new comments on the previous round's fixes that
   are nitpicks, or the same point again. No review within the wait is not a failure; say so in the report. Call
   the PR clean only if CodeRabbit reviewed it once, Greptile shows 5/5 on the head, and no accepted finding remains
   open.
10. **Create follow-up issues.** Do not wait to be asked. For everything found while working this issue that is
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
     that milestone can ship (a bug or gap in what this issue delivers), say so in the report (step 11).
   - Not for trivia you can fix inside the issue's scope, and not for vague hunches: only things you can state with
     acceptance criteria. Never put real data or file names in an issue.
11. **Report** in a few lines: the PR link, what changed, the check results, the review comments (by reviewer) and
    what was done about each (including review-body findings, every accepted finding that remains open and why, and
    CodeRabbit nitpicks and outside-diff comments), Greptile's final score and the commit it reviewed, which commit CodeRabbit reviewed (later fix commits are reviewed
    by Greptile only), and the follow-up
    issues created (number and title), marking any that look needed for this issue's milestone. Then stop; the user
    reviews and merges.
