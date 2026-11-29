[CmdletBinding()]
param(
    [string]$JarPath = 'target/ci-failure-triage.jar'
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $JarPath -PathType Leaf)) {
    throw 'Build the executable JAR first with mvn clean verify.'
}

$fixtures = 'src/test/resources/fixtures/flake-history'
$demo = Join-Path 'target' ('flake-history-demo-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $demo | Out-Null
$db = Join-Path $demo 'triage.sqlite'
$passing = Join-Path $demo 'intermittent-pass.xml'
$failing = Join-Path $demo 'intermittent-failure.xml'
$log = Join-Path $demo 'intermittent-failure.log'
$metadata = Join-Path $demo 'execution.properties'
Copy-Item -LiteralPath (Join-Path $fixtures 'intermittent-pass.xml') -Destination $passing
Copy-Item -LiteralPath (Join-Path $fixtures 'intermittent-failure.xml') -Destination $failing
Copy-Item -LiteralPath (Join-Path $fixtures 'intermittent-failure.log') -Destination $log
$settings = (Get-Content -LiteralPath (Join-Path $fixtures 'settings.properties') -Raw).TrimEnd()
$firstStart = [datetimeoffset]::Parse('2025-02-01T09:00:00Z')

Write-Output 'Synthetic demo: ten invented executions with matching settings.'
foreach ($attempt in 1..10) {
    $id = 'synthetic-{0:D2}' -f $attempt
    $start = $firstStart.AddMinutes(2 * ($attempt - 1))
    @(
        $settings
        "ATTEMPT=$attempt"
        "EXECUTED_AT=$($start.ToString('o'))"
        "COMPLETED_AT=$($start.AddMinutes(1).ToString('o'))"
        'CONCLUSION=FAILURE'
    ) | Set-Content -LiteralPath $metadata -Encoding UTF8

    $intermittentFails = $attempt -in @(2, 5, 8)
    $report = if ($intermittentFails) { $failing } else { $passing }
    & java -jar $JarPath import-junit $report --db $db --run-id $id --metadata $metadata | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "JUnit import failed for $id." }

    if ($intermittentFails) {
        & java -jar $JarPath import-log $log --db $db --run-id $id | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Log import failed for $id." }
    }
}

Remove-Item -LiteralPath $passing, $failing, $log, $metadata
Write-Output "Saved synthetic database: $db"
& java -jar $JarPath flake-history synthetic-10 --db $db
if ($LASTEXITCODE -ne 0) { throw 'Could not reopen the synthetic history.' }
