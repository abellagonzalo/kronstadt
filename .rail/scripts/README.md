# rail on kronstadt: the issue-worker

`.rail/pipelines/issue-worker.yaml` runs [rail](https://github.com/abellagonzalo/rail)
over this repo's `ready-for-agent` issues. It and the helpers in this directory
started as copies of rail's own `pipelines/issue-worker.yaml` and
`scripts/rail/`; they are kronstadt's now and change independently.

Everything rail touches lives under `.rail/`: the pipeline and these helpers are
committed; `.rail/state/` (run records, queue, outcomes, notifications log) and
`.rail/worktrees/` are not.

## What a run does

1. `setup` writes every open issue labelled `ready-for-agent` (oldest first) to
   `.rail/state/queue.json`.
2. For each issue, up to 10 per run:
   - `check-limits` stops the loop once the Claude 5-hour or weekly usage is
     nearly used up (see [Usage limits](#usage-limits)).
   - `create-worktree` cuts `.rail/worktrees/issue-<n>` on a fresh branch
     `rail/issue-<n>` from `origin/main` and runs `./gradlew installDist` in it,
     so `.mcp.json`'s `server/build/install/kronstadt/bin/kronstadt` exists
     there. The agent profile passes `--mcp-config=.mcp.json
     --strict-mcp-config`, so the agents use that worktree's own Kronstadt for
     `.kt` files, as `CLAUDE.md` requires, and no other MCP server. A failing
     build aborts the run: `main` itself does not build.
   - `check_issue` (read-only agent session) replies needs-human if the issue
     is not ready: open questions, stale, already done, superseded, blocked, or
     already in flight.
   - `implement`, resumed from it, runs `/mattpocock-skills:implement`, reviews with the
     `mattpocock-skills:code-review` skill against `origin/main`, and commits once
     `./gradlew build` passes (plus the contract tests when the change touches
     `lsp/` or the server's kotlin-lsp wiring).
   - `open_pr` pushes and opens a PR (`Closes #<n>`) whose body lists the
     session's `Decisions to check` and what it `Noticed, not fixed`; the
     issue gets a comment linking it and loses `ready-for-agent`;
     `auto-merge` turns on GitHub auto-merge (squash).
   - `wait-for-merge` polls the PR until it merges, up to
     `merge_wait_seconds` (default 30 minutes), so the next issue is cut from a
     `main` that has it: many queued issues touch the same code. It never
     fails; a PR still open or closed after the wait is recorded as
     `#<n> not merged (<state>)` and the loop goes on.
   - `find_followups`, resumed from the same session, picks at most one item
     from the PR body's `Noticed, not fixed` list, and usually none: only a
     defect outside the PR's diff (wrong behaviour, or docs contradicting the
     code) that no open issue tracks yet; related defects may share the one
     issue. `file-followups` files it as a `needs-triage` issue and adds a
     line naming it to the PR body.
   - The worktree is always removed; the branch stays until the PR merges.
3. needs-human: the question is posted on the issue, relabelled `needs-info`.
4. error: the failure is posted on the issue, relabelled `needs-triage`; a fatal
   pattern, a CLI error or a failing `pick_issue`/`create_worktree` aborts the
   run. Running out of usage mid-stage, or a fatal pattern (not logged in, or
   bypass mode refused as root), defers the issue instead (it keeps its label,
   and nothing is posted); running out of usage then stops the loop. Errors after the PR opened (merge wait, follow-ups) leave the
   label alone.
5. At the end of every run: `prune-merged-branches` deletes local
   `rail/issue-<n>` branches whose PR merged; `update-main` fast-forwards the
   local `main` to `origin/main` (never fails the run); `summary` appends one
   line to `.rail/state/notifications.log`.

## Merging

`auto-merge` runs `gh pr merge --auto --squash`: the PR merges once the checks
required on `main` pass. The repo needs "Allow auto-merge" and "Automatically
delete head branches" turned on, and the `Build` check required on `main`, or
PRs merge unreviewed and untested.

## Usage limits

`check-limits <session_pct> <weekly_pct>` reads Claude's undocumented OAuth
usage endpoint with the token from `$CLAUDE_CONFIG_DIR/.credentials.json`
(default `~/.claude/.credentials.json`). It fails open: on macOS, where Claude
Code keeps its credentials in the keychain, it warns and lets every issue
through. The `exhausted_patterns` on the claude profile are then the only stop:
a limit hit mid-stage defers the issue and ends the loop.

## Index caches

Each worktree gets its own kotlin-lsp index under
`~/Library/Caches/kronstadt/index/` (about 1.2 GB). Once `remove-worktree` has
removed the worktree, the next Kronstadt to start deletes its index
(`IndexDirectories.prune`), so rail's indexes do not pile up.

## Running it

From the repo root, with `rail`, `claude`, `gh` (authenticated, with push
access), `git`, `jq`, `curl`, JDK 25 and `kotlin-lsp` on `PATH`:

```sh
go install ./cmd/rail                        # in a rail checkout
rail validate .rail/pipelines/issue-worker.yaml
rail run .rail/pipelines/issue-worker.yaml --state-dir .rail/state
rail status <run_id> --state-dir .rail/state
```

`--input label=<other>` works a different label; with a label no issue carries,
the run is a harmless smoke test (empty queue, exit 0).

The agents run with `--permission-mode=bypassPermissions`: run this only where
unattended edits, pushes and GitHub writes are acceptable. Claude Code refuses
that mode as root unless `IS_SANDBOX=1` is set: on a sandbox box that runs as
root, start the run with `IS_SANDBOX=1 rail run ...`.

Exit codes: 0 queue drained, 1 aborted or failed, 3 needs-human, 130 interrupted.
