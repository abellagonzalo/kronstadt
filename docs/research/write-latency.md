# Where kt_edit and kt_rename_symbol spend their time

2026-11-30 · issue #222

**TL;DR.** Nearly all of a write's time is kotlin-lsp working. Kronstadt's own work (resolving, splicing, analysing the result, writing to disk) is 0.1–0.4 s. The cost comes from how many requests Kronstadt sends and in what order:

- A plain one-file `kt_edit` (4.05 s on its first write) splits about evenly between **Validation's diagnostics pulls** (1.9 s, mostly the base pull) and **removing the imports the change made unused** (1.8 s, all of it kotlin-lsp's organize-imports).
- A `kt_rename_symbol` across 6 files (10.3 s) is **kotlin-lsp's own `textDocument/rename`** (4.55 s), Validation (3.8 s: 12 pulls, one after another), and imports (1.7 s).
- A `kt_edit` that changes a header (what `CollateralCheck` compares: a Symbol's kind, receiver, parameters and type) with Usages in other files (13.7 s) is mostly the **collateral check** (10.2 s: 22 pulls, one after another, over 11 files).

`kt_rename_symbol` does **not** run the collateral check; only `kt_edit` does.

Follow-ups filed: #223 (lazy base pull in the collateral check, measured −41% on later writes, results identical), #224 (skip organize-imports when every import's name is still referred to), #225 (concurrent pulls, measured correct, −24 to −31% on Validation), #226 (kotlin-lsp 271.3588.0 regression found on the way).

## Method

- **Target:** square/kotlinpoet 2.4.0 in a benchmark run worktree. Each session started from a frozen Index Seed, as the benchmark does.
- **kotlin-lsp 271.3588.0**, not the 271.2085.0 the benchmark ran on. Homebrew upgraded it on 2026-11-28, after those runs. Downloading the old version to repeat the baseline was blocked in this session, and it is still to do. 271.2085.0's seed wasn't a warm start for 271.3588.0, so a separate seed was frozen for it. The phase structure below comes from Kronstadt's code, not from the kotlin-lsp version. The per-call totals are comparable to the benchmark's (first `kt_edit` 4.05 s against 4.6/7.2 s, rename 10.3 s against 9.2/10.9 s).
- **Probes:** temporary timing spans, enabled by an env var, around each phase of `Edit.apply`, `RenameSymbol.rename`, `ShadowWorkspace.validate`, `CollateralCheck.check` and `FindSymbol`, and around each kotlin-lsp request in `LspCodeIntelligence.Session`. They were removed again; none is committed.
- **Driver:** a throwaway MCP client that starts the installed server, then makes the benchmark's calls: `kt_find_symbol`, then the write and its reverse three times each (6 writes per session). That separates the **first write** of a session, which matches the benchmark's single write, from **later writes**.
- **Runs:** 4 sessions for `kt_edit` and 4 for `kt_rename_symbol`, plus 2 to 3 per prototype. Medians below, with ranges.

## Phase breakdown

### kt_edit: `edit_in` on `FileSpec/writeTo(Path)` (the benchmark's edit, 1 file)

| Phase | First write (n=4) | Later writes (n=20) |
|---|---|---|
| **Total** | **4.05 s** (3.89–4.94) | **2.62 s** (2.14–3.59) |
| Readiness wait | 0 | 0.87 s |
| Resolving the Symbol and applying | 0.35 s | 0.39 s |
| Removing imports made unused (organize-imports) | 1.77 s | 0.79 s |
| Validation: base pull | 1.35 s | 0.30 s |
| Validation: analysing the current text | 0.02 s | 0.02 s |
| Validation: current pull | 0.55 s | 0.32 s |
| Collateral check (no header changed) | 0.01 s | 0.00 s |
| Write-back | 0.003 s | 0.001 s |

Resolving and applying are timed together; applying is a text splice, so the 0.35 s is resolving. It takes that long because the call gives no `file`, so the Symbol Path is looked up through the index.

### kt_rename_symbol: `ClassName/canonicalName` → `fqName` (6 files, 16 Usages)

| Phase | First write (n=4) | Later writes (n=20) |
|---|---|---|
| **Total** | **10.3 s** (9.9–11.0) | **5.1 s** (4.6–6.3) |
| kotlin-lsp `textDocument/rename` | 4.55 s | 1.39 s |
| Removing imports made unused | 1.69 s | 1.03 s |
| Validation: base pull (6 files) | 2.38 s | 0.83 s |
| Validation: current pull (6 files) | 1.25 s | 0.87 s |
| Validation in all (pulls, analysing, filtering) | 3.76 s | 1.75 s |
| Resolving, `prepareRename`, applying, analysing, write-back, report | 0.2 s | 0.1 s |
| Readiness wait (not probed directly) | 0 | ~0.9 s |

### kt_edit that changes a header with Usages: `nestedClass(name: String)` → `nestedClass(name: String, unused: Int = 0)`

| Phase | First write (n=2) | Later writes (n=10) |
|---|---|---|
| **Total** | **13.7 s** | **8.0 s** |
| Collateral check | 10.2 s | 6.3 s |
| … finding Usages (`references`) | 1.1 s | 0.3 s |
| … base pull (11 files) | 6.2 s | 3.6 s |
| … current pull (11 files) | 2.9 s | 2.2 s |
| Removing imports made unused | 2.1 s | 0.6 s |
| Validation | 1.0 s | 0.2 s |

### What dominates, and how it scales

- **Diagnostics pulls grow linearly with the number of files.** Each file costs about 0.4–0.6 s at its base on a first write and 0.1–0.4 s later, one after another. Validation pulls every edited file twice, and the collateral check every using file twice (up to `CollateralErrors.MAX_FILES`).
- **The first pull of a text is the costly one.** Pulling an unchanged text again took 34–311 ms (median per batch), against 0.3–1.6 s the first time, so kotlin-lsp caches its analysis per text. A pull doesn't re-highlight from scratch. The cost is re-analysis after a `didChange`, and no cheaper LSP request reports errors.
- **organize-imports costs 0.25–1.8 s per call** and runs once or twice per changed file. On 271.3588.0 later writes always take the second round-trip (#226). The benchmark edit's first write made one call, so its 1.77 s isn't inflated by that regression.
- **A write followed immediately by another pays the readiness settle.** Every write-back starts a short (~30 ms) Indexing progress in kotlin-lsp. `ReadinessTracker` then waits `SETTLE` (1 s) of quiet before the next call, so a write within a second of the previous one waits ~0.9 s. An agent normally thinks for longer than that between calls, and none of the benchmark's first writes waited. No follow-up was filed.

## The options from the issue

| Option | Verdict | Evidence |
|---|---|---|
| Pull several files concurrently | **Correct, worth doing (#225)** | 132 of 132 concurrent pulls matched the one-by-one pulls, including a rejected 2-file edit with real errors. Validation of the 6-file rename: 3.76 → 2.85 s on a first write, 1.75 → 1.20 s later. kotlin-lsp overlaps the work only partly. All files must be brought to the round's text before any pull starts. |
| Start the base pull earlier / reuse it | **Not recommended as such** | Base diagnostics depend on every file's text, so reusing them across calls needs a whole-workspace key. The later-write base pull is already cheap (0.3 s for 1 file) thanks to kotlin-lsp's own cache. Skipping base pulls that can't matter is better: see the next row. |
| Limit the collateral check to the files that can be affected | **Yes, by skipping base pulls rather than files (#223)** | The check reports only new errors, so a file with no error now needs no base pull. Prototype: collateral check 10.2 → 8.1 s on a first write, 6.3 → 3.7 s later (−41%; the first-write figure rests on 2 runs, 6.6–9.5 s), with byte-for-byte identical results for a breaking change with 24 Collateral Errors. Narrowing the files themselves would need judging which Usages a change can break, which risks missing errors. |
| A cheaper request than a full pull | **No** | See "first pull of a text" above: the cost is analysis, not the request. |
| (new) Skip organize-imports when nothing can have become unused | **Worth doing (#224)** | It is 1.7–1.8 s of a first write and 0.6–1.0 s later. In the benchmark edit every import's name is still referred to after the Edit, and a pre-check that counts a referred-to name as used only ever errs toward keeping an import. Not prototyped. |

## The first kt_find_symbol

| Part | Called right at launch (n=9) | Called 30 s after launch (n=2, whole call) |
|---|---|---|
| Readiness (the seed loading, plus the 1 s settle) | 4.4–6.2 s | 0 |
| kotlin-lsp's first `workspace/symbol` | 1.4–1.7 s (`canonicalName`), 4.5–9.6 s (`writeTo`) | 1.6 s (`canonicalName`), 5.3 s (`writeTo`) |
| Analysing the hits (Kronstadt) | ~0.1 s | ~0.1 s |

The second query (`FunSpec`) took 0.6–1.4 s. So the first call is slow for two reasons, neither of which is Kronstadt's work. First, it waits for kotlin-lsp to load the seed when called right at launch. Second, kotlin-lsp's first `workspace/symbol` request is slow by itself, depending on the query, even after 30 s idle. That second part is a warm-up cost in kotlin-lsp, not the seed still loading. One option would be to send a cheap `workspace/symbol` in the background once readiness is reached. That wasn't measured, and no issue was filed for it.

## Caveats

- One target project and one machine (10-core ARM, kotlin-lsp heap 2 GB).
- kotlin-lsp 271.3588.0, not the tested 271.2085.0. The phase structure and the relative costs are Kronstadt's. The absolute numbers on 271.2085.0 will differ somewhat, and the import step there should need one round-trip instead of two.
- 2 to 4 sessions per scenario. The first-write numbers are consistent within each scenario (ranges above) but come from few samples.
