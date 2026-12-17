## Kotlin code

Use Kronstadt for every change to a `.kt` file, production and test code alike, including new files: create them with `kt_edit`'s `create` Operation. Use another tool only when a Kronstadt tool failed or gave a wrong result. If that happens, say so, use the other tool for that one change only, and open an issue for the bug at the end.

## Working an issue

- If your change makes a doc under `docs/`, a `GLOSSARY.md` entry, an ADR's consequences or a doc comment wrong, fix it in the same PR. Don't leave it for a follow-up issue.
- Fix code-review findings on lines your PR adds or changes in the same PR. Only findings on code you didn't touch may be left out.

## Agent skills

### Issue tracker

Issues and specs live in this repo's GitHub Issues (`gh` CLI). See `docs/agents/issue-tracker.md`.

### Triage labels

Default vocabulary: `needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` and `docs/adr/` at the repo root. See `docs/agents/domain.md`.
