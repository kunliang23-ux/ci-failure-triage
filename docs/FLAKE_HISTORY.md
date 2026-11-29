# Repeated test execution history

`flake-history` shows how a reported test's outcome varied across saved executions with the same declared settings. It reads SQLite in one read-only snapshot. It can analyze local imports and GitHub Actions job bundles after their original files are gone.

```powershell
java -jar target/ci-failure-triage.jar flake-history RUN_ID --db data/triage.sqlite
```

Replace `RUN_ID` with the saved local run ID. For a GitHub import, use the `github-…` ID printed by the importer.

## Comparable executions

An additional execution must match the selected run on known, exact values for `COMMIT`, `REPOSITORY`, `WORKFLOW`, `JOB`, `ENVIRONMENT`, `OS`, `ARCHITECTURE`, `TOOLCHAIN`, `DEPENDENCY_FINGERPRINT`, `TEST_COMMAND`, and `TEST_CONFIGURATION`. Use the tested checkout commit, including the tested merge SHA for a PR where applicable. The command lists each excluded run and the missing or different settings. When the selected run has incomplete settings, the history shows its own observations and explains why other runs were excluded.

For a local import, supply execution settings in a UTF-8 `--metadata` properties file. Use the exact command in `TEST_COMMAND` and record the suite or test selection, test-data revision, and seed settings in `TEST_CONFIGURATION`. For example, `TEST_CONFIGURATION=suite=all-unit|data=fixture-set-v2|seed=42` identifies an execution with a fixed seed. Describe the actual seed policy when there is no explicit seed. Include relevant profiles, shards, or other inputs in the same identifier. Omit fields whose values cannot be established. The identifier is compared as text. Keep the spelling and ordering consistent for equivalent settings. GitHub imports use their stored manifest values. See [execution metadata](COMPARISON.md#execution-metadata) and [GitHub bundle metadata](GITHUB_IMPORT.md#producer-and-bundle-format).

Each distinct saved run ID is one execution. Attempt numbers identify retries within their original workflow run and appear when known. Reimporting identical evidence into one run leaves the counts unchanged. Separate run IDs keep separate observations even when the report bytes match. History includes matching executions before and after the selected run. It uses completed failed jobs with valid JUnit observations. Conclusion and execution timestamps are informational for history. A matching log-only job contributes missing outcomes for tests observed in other included executions. [SQLite storage](STORAGE.md#run-identity-and-metadata)

## Identity, outcomes, and evidence

- Match the reported class and test name, using the full suite path to distinguish tests that share them. A result with an incomplete suite path can count when the known class and name point to just one suite in the included history and there is one candidate result in that execution.
- A repeated identity within an execution or a plausible result with an unknown class is ambiguous when it prevents a unique match. The report displays the candidate XML observations without counting any of them as the test's result. A classless observation with no matching named test still appears as ambiguous. Multiple possible histories can cite the same ambiguous observation.
- A test with no matching result in a comparable run is missing. A job's conclusion and log diagnostics describe that job's evidence. Test outcomes come from saved JUnit results.
- `sample size` counts passed, failed, and errored outcomes. The skipped, missing, and ambiguous counts are shown separately.

| Status | Rule |
| --- | --- |
| `OBSERVED_INCONSISTENT` | At least one pass and at least one failure or test error. |
| `INSUFFICIENT_EVIDENCE` | Fewer than two usable outcomes. |
| `only passes observed` | Two or more usable outcomes, all passes. |
| `only failures or errors observed` | Two or more usable outcomes, all failures or test errors. |

The report lists executions by saved run ID, shows attempt numbers when available, and gives each included run's outcome for each test. XML evidence shows source filenames and approximate SAX diagnostic locations. Saved numbered log lines appear when their reported class and test name uniquely identify a counted JUnit observation in the same run. A log identity without suite context cannot disambiguate separate suites. Filenames and console diagnostics use the existing display rules for home-directory masking.

An inconsistency means that both outcomes occurred under matching recorded settings. Unrecorded runtime inputs can still differ, and the sample describes the saved executions. For retry history, save separate executions with fresh run IDs. Producer-specific retry markers embedded within a single XML testcase remain outside the supported JUnit XML subset. Report length grows with the number of included runs and test identities. See [JUnit XML input](JUNIT_XML_IMPORT.md) and [log evidence](LOG_IMPORT.md).

| Exit | Meaning |
| --- | --- |
| `0` | History read successfully, including insufficient evidence. |
| `1` | Database or saved-run error. |
| `2` | Invalid arguments. |

## Offline synthetic demo

From the repository root after building the JAR, run the PowerShell script.

```powershell
.\scripts\demo-flake-history.ps1
```

The script opens a fresh database in an ignored directory under `target/`. It imports ten synthetic executions with distinct run IDs and attempt numbers. The same settings and commit are declared for each execution. Attempts 2, 5, and 8 use the report with the intermittent failure. Every attempt has a failing control, so each synthetic job records a `FAILURE` conclusion. The input copies are removed before the history query.

| Synthetic test | Passed | Failed | Sample size | Status |
| --- | ---: | ---: | ---: | --- |
| `example.RetryTest#intermittent` | 7 | 3 | 10 | `OBSERVED_INCONSISTENT` |
| `example.RetryTest#passingControl` | 10 | 0 | 10 | only passes observed |
| `example.RetryTest#failingControl` | 0 | 10 | 10 | only failures or errors observed |

The script prints the database path. Use it again with `flake-history synthetic-10 --db DATABASE_PATH` to reopen the same evidence.

## Save a real rerun

Run from the project root at the commit you want to test, with the JAR already built. Replace the report filename and metadata path with your test's report and the settings recorded for this execution. Record `TEST_COMMAND=mvn test` for this example. Save the prior execution under a separate run ID before running Maven again.

```powershell
$jar = 'target/ci-failure-triage.jar'
$db = 'data/repeated-tests.sqlite'
$metadata = 'data/example-execution.properties'
$reportPath = 'target/surefire-reports/TEST-example.ProjectTest.xml'
New-Item -ItemType Directory -Force -Path 'data' | Out-Null

$commit = git rev-parse HEAD
if ($LASTEXITCODE -ne 0) { throw 'Could not identify the tested commit.' }
$started = [datetime]::UtcNow
mvn test
$mavenExit = $LASTEXITCODE

$report = Get-Item -LiteralPath $reportPath -ErrorAction SilentlyContinue
if ($null -ne $report -and $report.LastWriteTimeUtc -ge $started) {
    $runId = 'rerun-' + [guid]::NewGuid().ToString('N')
    java -jar $jar import-junit $reportPath --db $db --run-id $runId --metadata $metadata --commit $commit
    if ($LASTEXITCODE -eq 0) { java -jar $jar flake-history $runId --db $db }
} else {
    Write-Output "Maven exit $mavenExit. No fresh JUnit report was available."
}
```

Maven can write a JUnit report when tests fail. That report can be imported even after a nonzero Maven exit. The freshness check keeps an older XML report from being attributed to this rerun.
