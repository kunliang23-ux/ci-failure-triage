# Failure triage evaluation dataset

Dataset version `0.1.0` contains 80 synthetic cases in 25 bug families. It covers failure classification, evidence sufficiency, exact log citations, grounded debugging steps, and diagnostic grouping. Five cases reuse sanitized project log fixtures. The remaining cases were drafted from simulated faults. The answer key was written from those faults and source diagnostics.

Every case and grouping label is **pending human review**. The manifest identifies this version as a draft.

| Split | Cases | Distinct families | Supported | Insufficient | Grouping pairs |
| --- | ---: | ---: | ---: | ---: | ---: |
| Development | 48 | 15 | 28 | 20 | 5 |
| Validation | 16 | 5 | 13 | 3 | 5 |
| Held-out | 16 | 5 | 14 | 2 | 5 |
| Total | 80 | 25 | 55 | 25 | 15 |

Each diagnostic category has 16 cases. All cases have a build log. Thirty-two also have JUnit XML. The 15 grouping pairs include eight matches and seven separate diagnostics. Each case asks for one focal failure. Most logs are short excerpts, including summary-only and truncated captures.

## Files and labels

Every split has the same layout. Paths in an input index are relative to its `inputs/` directory.

| File | Contents |
| --- | --- |
| `<split>/inputs/cases.json` | Array of `id` and `input_files` records. Each case has a neutral ID, a `build.log`, and an optional `report.xml`. |
| `<split>/inputs/grouping-pairs.json` | Array of pair IDs with `left_case` and `right_case` references to two cases in the split. |
| `<split>/answer-key/cases.json` | Category, evidence sufficiency, label basis, debugging steps, provenance, review status, and the applicable evidence fields. |
| `<split>/answer-key/grouping-pairs.json` | `same_group`, rationale, the cited diagnostic for each case, and review status. |
| `manifest.json` | Schema and dataset versions, review state, split seed, case and pair memberships, counts, and SHA-256 hashes for the input artifacts, indexes, and answer keys. |

Join the two case records by `id`. The answer key records `bug_family`, `template_id`, `execution_group`, and the explicit `synthetic` flag. The `provenance` field distinguishes authored examples from reused fixtures and names the repository-relative source fixture when applicable. The `label_basis` explains the simulated fault or the source observation that supported the label.

The diagnostic labels are `ASSERTION_ERROR`, `MISSING_DEPENDENCY`, `COMPILATION_ERROR`, `TIMEOUT`, and `UNKNOWN`. Evidence sufficiency is a separate judgment. `SUPPORTED` means the observed mechanism in `expected_observation` is grounded in the cited text. It can describe the immediate failure while leaving the source-level cause open. `INSUFFICIENT` records the details needed for that explanation in `missing_information`. An assertion can report a mismatch while leaving the calculation behind it unknown. An `UNKNOWN` case can still document a concrete failure outside the available categories.

Every label includes `acceptable_next_steps`. Equivalent wording is acceptable when the proposed check obtains the same evidence or investigates the same grounded hypothesis. In insufficient cases, the steps collect the missing information.

Each citation records `file`, inclusive one-based `start_line` and `end_line`, and a verbatim `quote` of those physical lines joined with LF. Filenames are local to the case. Blank lines count, and final line terminators do not add a line. JUnit XML supplies supplemental test evidence. It uses the project's separate XML location semantics. Corpus text uses UTF-8 and LF so file hashes and citations remain stable across checkouts. [Log evidence](../docs/LOG_IMPORT.md) · [JUnit XML](../docs/JUNIT_XML_IMPORT.md)

Each grouping pair compares the focal diagnostic in two case logs. The answer key cites both diagnostic blocks. A positive pair represents diagnostics that would group if they appeared in one log under the project's grouping policy. Category and diagnostic details such as exception type, dependency version, compiler symbol, asserted value, and timeout budget matter. Presentation differences such as stack positions can still group. `UNKNOWN` findings stay separate. A shared cause requires additional evidence. [Grouping policy](../docs/GROUPING.md)

## Split policy

Families are the units of assignment. The split seed is `9409`. Each category has five families. Its family containing an existing rule fixture is pinned to development. The other four families are ranked by the lowercase SHA-256 hex of UTF-8 `seed|category|bug_family` in ascending order. The first two go to development, the third to validation, and the fourth to held-out. The corpus uses three- and four-case families to reach the 60/20/20 case split. The manifest fixes the resulting IDs.

Related scenario templates, variants, and reruns stay with their family. Each case holds the artifacts from one simulated execution. Repeat executions share an `execution_group` when they belong to a retry lineage. Stock Maven, Surefire, and JVM output framing can appear in multiple splits. The scenario-specific diagnostic templates stay together.

Use development for writing rules and prompts and validation for tuning choices. Reserve both held-out folders for review and the locked evaluation. Supply only the intended split's `inputs/` directory to a predictor. Human review also checks for paraphrased near-duplicates and related scenarios that were registered under separate family or template IDs.

## Validate offline

Run from the repository root. These commands start Windows PowerShell 5.1 with the `RemoteSigned` policy for that process. For PowerShell 7 use `pwsh -NoProfile -File ./evaluation/validate.ps1` with the same script options.

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\evaluation\validate.ps1
$LASTEXITCODE
```

The validator reports case counts by split and category and counts distinct bug families. Add `-ShowFamilies` for a human review view with the case count for each named family.

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\evaluation\validate.ps1 -ShowFamilies
```

The default check reads the corpus and exits with code `0` when it passes. A failure reports the affected file, case, or constraint and exits nonzero. Checks cover unique IDs, input-only fields, files and JUnit XML roots, category names, citation bounds and quoted text, seeded assignment, declared family and rerun separation, identical artifact bytes across splits, pair membership, review status, and manifest counts and hashes. Reviewers establish semantic correctness and determine whether the cited lines support the observation.

## Review and freeze before tuning

Review each case and each grouping pair. Start with one development case using these commands.

```powershell
$split = 'development'
$inputs = "evaluation/$split/inputs"
$answers = "evaluation/$split/answer-key"
$index = Get-Content -LiteralPath "$inputs/cases.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$key = Get-Content -LiteralPath "$answers/cases.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$case = $index | Select-Object -First 1
$answer = $key | Where-Object { $_.id -ceq $case.id }
$line = 0
Get-Content -LiteralPath "$inputs/$($case.id)/build.log" -Encoding UTF8 |
    ForEach-Object { '{0,3} | {1}' -f (++$line), $_ }
$answer | ConvertTo-Json -Depth 12
```

- Check that the log and any XML describe the same execution and contain only sanitized data.
- Choose the category from the observed diagnostic and check sufficiency separately. Ask what each cited line establishes and which facts remain unknown.
- Check each inclusive range against its quoted file. Confirm the observation follows from its citations and that each next step is relevant to the evidence or a specific gap.
- Review similar variants and grouping pairs for meaningful differences in values, types, versions, symbols, or budgets. Keep genuinely related scenarios and reruns together.
- Mark each accepted entry `"review_status": "reviewed"` in the case or grouping answer key. Resolve disagreements and edit the answer key before marking the entry reviewed.

If you accepted every case and grouping label during review, you can record the statuses together. Skip this block if you already recorded them individually.

```powershell
& {
    $ErrorActionPreference = 'Stop'
    $manifest = Get-Content -LiteralPath 'evaluation/manifest.json' -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($manifest.review_state -cne 'pending_human_review') { throw 'Expected a draft dataset.' }
    $utf8 = [System.Text.UTF8Encoding]::new($false)

    foreach ($split in 'development', 'validation', 'held-out') {
        foreach ($task in 'cases', 'grouping-pairs') {
            $path = (Resolve-Path -LiteralPath "evaluation/$split/answer-key/$task.json").Path
            $parsed = Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
            $rows = @(foreach ($row in $parsed) {
                if ($row.review_status -cnotin @('pending_human_review', 'reviewed')) { throw "Invalid review status in $task for $split." }
                $row.review_status = 'reviewed'
                $row
            })
            $json = (ConvertTo-Json -InputObject $rows -Depth 16).Replace("`r`n", "`n") + "`n"
            [IO.File]::WriteAllText($path, $json, $utf8)
        }
    }
}
```

After reviewing all case and grouping rows, freeze the corpus under a new version and verify it.

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\evaluation\validate.ps1 -FreezeVersion 1.0.0
if ($LASTEXITCODE -ne 0) { throw 'Resolve the validation error and retry the freeze.' }
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\evaluation\validate.ps1 -RequireFrozen
if ($LASTEXITCODE -ne 0) { throw 'Frozen dataset verification failed.' }
Get-FileHash -LiteralPath 'evaluation/manifest.json' -Algorithm SHA256
```

`-FreezeVersion` checks every review status and the existing split membership before writing the new version, counts, and byte hashes in one manifest replacement. If validation fails, the draft manifest stays intact. Use `-RefreshManifest` to update draft hashes after reviewing edits while review is still in progress. Both commands reject an already frozen manifest. Record the version and manifest hash with the frozen snapshot. Publish later data or label corrections as a new version so prior evaluations remain reproducible.

## Day 14 prediction and scoring handoff

After the rules, prompts, and evaluator configuration are locked, verify the frozen dataset and stage the held-out inputs from the scoring workspace. Development and validation use their own prediction directories.

```powershell
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\evaluation\validate.ps1 -RequireFrozen
if ($LASTEXITCODE -ne 0) { throw 'Use a reviewed, frozen dataset.' }
$split = 'held-out'
$run = Join-Path 'target/evaluation' ($split + '-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $run -Force | Out-Null
Copy-Item -LiteralPath "evaluation/$split/inputs" -Destination (Join-Path $run 'inputs') -Recurse
```

Give the predictor access to only its locked code and the staged `inputs/` directory. For a repository-aware agent, run it in a separate workspace or job with those files. Keep the full checkout, answer keys, and manifest in the scoring workspace.

The Day 14 predictor reads `inputs/cases.json`, opens each case's indexed files, and emits one row per ID in `cases.predictions.json`. Record `id`, `predicted_category`, `evidence_sufficiency`, the proposed observation or abstention, citations, and suggested next steps. Each predicted citation uses a local filename and inclusive line range. For `inputs/grouping-pairs.json`, find each case's focal diagnostic and emit `id` and `same_group` in `grouping-pairs.predictions.json`. The rules baseline can compare the category and normalized diagnostic text while skipping redundant build summaries. The CLI's displayed group IDs are scoped to their original log. Record the run's tool or model settings and the dataset version and hash in the scoring workspace.

Once both prediction files are complete, bring them back to `$run` and join them to the frozen answer key by ID. The join rejects duplicate prediction IDs and incomplete coverage.

```powershell
foreach ($task in @('cases', 'grouping-pairs')) {
    $predicted = Get-Content -LiteralPath "$run/$task.predictions.json" -Raw -Encoding UTF8 | ConvertFrom-Json
    $key = Get-Content -LiteralPath "evaluation/$split/answer-key/$task.json" -Raw -Encoding UTF8 | ConvertFrom-Json
    $byId = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
    foreach ($row in $predicted) {
        if ($row.id -isnot [string] -or [string]::IsNullOrWhiteSpace($row.id)) { throw "Invalid prediction ID in $task." }
        if ($byId.ContainsKey($row.id)) { throw "Duplicate prediction for $($row.id)." }
        $byId.Add($row.id, $row)
    }
    if ($byId.Count -ne $key.Count) { throw "ID coverage differs for $task." }
    $joined = foreach ($answer in $key) {
        if (-not $byId.ContainsKey($answer.id)) { throw "Missing prediction for $($answer.id)." }
        [pscustomobject]@{ id = $answer.id; prediction = $byId[$answer.id]; answer = $answer }
    }
    ConvertTo-Json -InputObject @($joined) -Depth 16 | Set-Content -LiteralPath "$run/$task.joined.json" -Encoding utf8
}
```

Use the joined rows to score category and sufficiency separately, check citation range and support, judge next-step equivalence, and assess positive and negative grouping pairs. Keep joined records in the scoring workspace.
