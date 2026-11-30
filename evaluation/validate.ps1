[CmdletBinding(DefaultParameterSetName = 'Validate')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Refresh')][switch]$RefreshManifest,
    [Parameter(Mandatory, ParameterSetName = 'Freeze')][string]$FreezeVersion,
    [Parameter(ParameterSetName = 'Validate')][switch]$RequireFrozen,
    [Parameter(ParameterSetName = 'Validate')][switch]$ShowFamilies
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$encoding = [System.Text.UTF8Encoding]::new($false, $true)
$splits = @('development', 'validation', 'held-out')
$categories = @('ASSERTION_ERROR', 'MISSING_DEPENDENCY', 'COMPILATION_ERROR', 'TIMEOUT', 'UNKNOWN')
$sufficiencyValues = @('SUPPORTED', 'INSUFFICIENT')
$reviewStatuses = @('pending_human_review', 'reviewed')
$freeze = $PSCmdlet.ParameterSetName -eq 'Freeze'
$updateManifest = $RefreshManifest -or $freeze
$files = @{}
$caseOwners = @{}
$pairOwners = @{}
$familyOwners = @{}
$templateOwners = @{}
$executionOwners = @{}
$artifactOwners = @{}

function Assert-Valid([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

function Assert-Fields($Record, [string[]]$Fields, [string]$Location) {
    Assert-Valid ($Record -is [pscustomobject]) "$Location must be a JSON object."
    $names = @($Record.PSObject.Properties.Name)
    Assert-Valid ($names.Count -eq $Fields.Count -and @($Fields | Where-Object { $_ -cnotin $names }).Count -eq 0) `
        "Missing or unexpected fields in $Location."
}

function Assert-Text($Value, [string]$Location) {
    Assert-Valid ($Value -is [string] -and -not [string]::IsNullOrWhiteSpace($Value)) "$Location must be nonblank text."
}

function Assert-TextList($Value, [string]$Location) {
    Assert-Valid ($Value -is [array] -and $Value.Count -gt 0) "$Location must be a nonempty array."
    foreach ($text in $Value) { Assert-Text $text $Location }
}

function Test-Integer($Value) {
    $Value -is [int] -or $Value -is [long]
}

function Register-File([string]$RelativePath) {
    $path = Join-Path $root $RelativePath
    Assert-Valid (Test-Path -LiteralPath $path -PathType Leaf) "Missing file '$RelativePath'."
    Assert-Valid (-not $files.ContainsKey($RelativePath)) "File referenced twice '$RelativePath'."
    $files[$RelativePath] = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
    $path
}

function Read-Json([string]$RelativePath, [switch]$Manifest) {
    $path = if ($Manifest) { Join-Path $root $RelativePath } else { Register-File $RelativePath }
    try {
        $json = $encoding.GetString([IO.File]::ReadAllBytes($path))
        $opening = if ($Manifest) { '{' } else { '[' }
        Assert-Valid ($json.TrimStart().StartsWith($opening)) 'Unexpected top-level JSON value.'
        # Preserve the JSON root until its shape has been checked on both runtimes.
        if ($PSVersionTable.PSVersion.Major -ge 7) {
            $document = ConvertFrom-Json -InputObject $json -NoEnumerate
        } else {
            $document = ConvertFrom-Json -InputObject $json
        }
    } catch {
        throw "Cannot read UTF-8 JSON file '$RelativePath'."
    }
    if (-not $Manifest) {
        foreach ($row in $document) {
            Assert-Valid ($row -is [pscustomobject]) "Expected a flat JSON array of objects in '$RelativePath'."
        }
    }
    $document
}

function Assert-SplitOwner([hashtable]$Owners, [string]$Key, [string]$Split, [string]$Kind) {
    if ($Owners.ContainsKey($Key)) {
        Assert-Valid ($Owners[$Key] -ceq $Split) "Split leakage for $Kind '$Key' across $($Owners[$Key]) and $Split."
    } else {
        $Owners[$Key] = $Split
    }
}

function Read-LogLines([string]$Path) {
    $text = $encoding.GetString([IO.File]::ReadAllBytes($Path)).Replace("`r`n", "`n")
    if ($text.Length -eq 0) { return }
    if ($text.EndsWith("`n")) { $text = $text.Substring(0, $text.Length - 1) }
    $text.Split([char]10)
}

function Assert-JUnitXml([string]$Path, [string]$Location) {
    $settings = [System.Xml.XmlReaderSettings]::new()
    $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    try {
        $reader = [System.Xml.XmlReader]::Create($Path, $settings)
        try {
            $xml = [System.Xml.XmlDocument]::new()
            $xml.XmlResolver = $null
            $xml.Load($reader)
        } finally {
            $reader.Dispose()
        }
    } catch {
        throw "Invalid XML in $Location."
    }
    Assert-Valid ($xml.DocumentElement.LocalName -cin @('testsuite', 'testsuites')) "Invalid JUnit XML root in $Location."
}

function Assert-Evidence($Citation, [string[]]$Lines, [string]$Location) {
    Assert-Fields $Citation @('file', 'start_line', 'end_line', 'quote') $Location
    Assert-Valid ($Citation.file -is [string] -and $Citation.file -ceq 'build.log') "Invalid evidence filename in $Location."
    $start = $Citation.start_line
    $end = $Citation.end_line
    Assert-Valid ((Test-Integer $start) -and (Test-Integer $end) -and $start -ge 1 -and
        $end -ge $start -and $end -le $Lines.Count) "Invalid inclusive evidence span in $Location."
    Assert-Text $Citation.quote "$Location quote"
    $quoted = $Lines[($start - 1)..($end - 1)] -join "`n"
    Assert-Valid ([string]::Equals($Citation.quote, $quoted, [StringComparison]::Ordinal)) `
        "Evidence quote does not match $Location."
}

function Get-Counts([array]$Labels, [int]$PairCount) {
    $categoryCounts = [ordered]@{}
    foreach ($category in $categories) { $categoryCounts[$category] = 0 }
    $sufficiencyCounts = [ordered]@{ SUPPORTED = 0; INSUFFICIENT = 0 }
    $families = @{}
    $synthetic = 0
    foreach ($label in $Labels) {
        $categoryCounts[$label.expected_category]++
        $sufficiencyCounts[$label.evidence_sufficiency]++
        $families[$label.bug_family] = $true
        if ($label.synthetic) { $synthetic++ }
    }
    [ordered]@{
        case_count = $Labels.Count
        bug_family_count = $families.Count
        synthetic_count = $synthetic
        grouping_pair_count = $PairCount
        category_counts = $categoryCounts
        sufficiency_counts = $sufficiencyCounts
    }
}

function Assert-Counts($Expected, $Actual, [string]$Location) {
    foreach ($key in $Actual.Keys) {
        $property = $Expected.PSObject.Properties[$key]
        Assert-Valid ($null -ne $property) "Missing manifest count '$Location/$key'."
        if ($Actual[$key] -is [System.Collections.IDictionary]) {
            Assert-Counts $property.Value $Actual[$key] "$Location/$key"
        } else {
            Assert-Valid ((Test-Integer $property.Value) -and $property.Value -eq $Actual[$key]) `
                "Manifest count mismatch for '$Location/$key'."
        }
    }
}

function Assert-SeededSplits([array]$Labels, [long]$Seed) {
    $families = $Labels | Group-Object -Property bug_family
    $ranker = [Security.Cryptography.SHA256]::Create()
    try {
        foreach ($category in $categories) {
            $pinnedCount = 0
            $ranked = foreach ($family in $families) {
                if ($family.Group[0].expected_category -cne $category) { continue }
                Assert-Valid (@($family.Group.expected_category | Sort-Object -Unique).Count -eq 1) `
                    "Bug family '$($family.Name)' has multiple categories for seeded assignment."
                if ('existing_fixture' -cin $family.Group.provenance.origin) {
                    $pinnedCount++
                    continue
                }
                $rankKey = "{0}|{1}|{2}" -f $Seed.ToString([Globalization.CultureInfo]::InvariantCulture), $category, $family.Name
                $rank = [BitConverter]::ToString($ranker.ComputeHash($encoding.GetBytes($rankKey))).Replace('-', '')
                [pscustomobject]@{ Family = $family.Name; Rank = $rank }
            }
            $ranked = @($ranked | Sort-Object -Property Rank)
            $positions = @('development', 'development', 'validation', 'held-out')
            Assert-Valid ($pinnedCount -eq 1 -and $ranked.Count -eq $positions.Count) `
                "Expected one fixture family and four seeded bug families in $category."
            for ($index = 0; $index -lt $ranked.Count; $index++) {
                $familyName = $ranked[$index].Family
                Assert-Valid ($familyOwners[$familyName] -ceq $positions[$index]) `
                    "Split seed $Seed assigns '$familyName' to $($positions[$index])."
            }
        }
    } finally {
        $ranker.Dispose()
    }
}

$manifest = Read-Json 'manifest.json' -Manifest
Assert-Fields $manifest @('schema_version', 'dataset_version', 'review_state', 'split_seed', 'totals', 'splits', 'files') 'manifest'
Assert-Valid ((Test-Integer $manifest.schema_version) -and $manifest.schema_version -eq 1) 'Unsupported manifest schema version.'
Assert-Valid ($manifest.dataset_version -cmatch '^[0-9]+\.[0-9]+\.[0-9]+$') 'Invalid dataset version.'
Assert-Valid ((Test-Integer $manifest.split_seed) -and $manifest.split_seed -ge 0) 'Invalid split seed.'
Assert-Valid ($manifest.review_state -cin @('pending_human_review', 'frozen')) 'Invalid dataset review state.'
if ($updateManifest) {
    Assert-Valid ($manifest.review_state -ceq 'pending_human_review') 'Frozen manifests are read-only. Use a new draft version for changes.'
}
if ($freeze) {
    Assert-Valid ($FreezeVersion -cmatch '^[0-9]+\.[0-9]+\.[0-9]+$' -and $FreezeVersion -cne $manifest.dataset_version) `
        'Specify a new dataset version to freeze, for example 1.0.0.'
}
if ($RequireFrozen) {
    Assert-Valid ($manifest.review_state -ceq 'frozen') 'Dataset is pending human review. Freeze it before evaluation.'
}
Assert-Fields $manifest.splits $splits 'manifest split inventory'

function Assert-ReviewStatus($Status, [string]$Location) {
    Assert-Valid ($Status -cin $reviewStatuses) "Invalid review status for $Location."
    if ($freeze -or $manifest.review_state -ceq 'frozen') {
        Assert-Valid ($Status -ceq 'reviewed') "$Location is pending human review."
    }
}

$splitStats = [ordered]@{}
$allLabels = [System.Collections.Generic.List[object]]::new()
foreach ($split in $splits) {
    $cases = @{}
    $inputRows = @(Read-Json "$split/inputs/cases.json")
    $labels = @(Read-Json "$split/answer-key/cases.json")
    foreach ($row in $inputRows) {
        Assert-Fields $row @('id', 'input_files') "$split input"
        $id = $row.id
        Assert-Valid ($id -is [string] -and $id -cmatch '^case-[0-9]{3}$') "Invalid case ID in $split."
        Assert-Valid (-not $caseOwners.ContainsKey($id)) "Duplicate case ID '$id'."
        $caseOwners[$id] = $split

        Assert-TextList $row.input_files "$id input files"
        Assert-Valid ("$id/build.log" -cin $row.input_files) "Missing build.log for $id."
        $lines = @()
        foreach ($inputFile in $row.input_files) {
            Assert-Valid ($inputFile -cin @("$id/build.log", "$id/report.xml")) "Unexpected input path for $id."
            $relative = "$split/inputs/$inputFile"
            $path = Register-File $relative
            Assert-SplitOwner $artifactOwners $files[$relative] $split 'identical artifact bytes'
            if ($inputFile.EndsWith('.log')) {
                $lines = @(Read-LogLines $path)
            } else {
                Assert-JUnitXml $path $relative
            }
        }
        $cases[$id] = @{ Lines = [string[]]$lines; Label = $null }
    }

    foreach ($label in $labels) {
        $common = @('id', 'template_id', 'execution_group', 'bug_family', 'synthetic', 'provenance',
            'expected_category', 'evidence_sufficiency', 'label_basis', 'acceptable_next_steps', 'review_status')
        $evidenceField = $label.PSObject.Properties['evidence_sufficiency']
        Assert-Valid ($null -ne $evidenceField -and $evidenceField.Value -cin $sufficiencyValues) `
            "Invalid evidence sufficiency in $split answer key."
        $supported = $evidenceField.Value -ceq 'SUPPORTED'
        $extra = if ($supported) { @('expected_observation', 'citations') } else { @('missing_information') }
        Assert-Fields $label ($common + $extra) "$split case label"
        $id = $label.id
        Assert-Valid ($id -is [string] -and $id -cmatch '^case-[0-9]{3}$' -and $cases.ContainsKey($id)) `
            "Answer key references a case outside $split."
        Assert-Valid ($null -eq $cases[$id].Label) "Duplicate label for '$id'."
        $cases[$id].Label = $label
        Assert-Valid ($label.expected_category -cin $categories) "Invalid diagnostic category for $id."
        Assert-Valid ($label.synthetic -is [bool]) "Missing synthetic flag for $id."
        Assert-Valid ($label.bug_family -is [string] -and $label.bug_family -cmatch '^[a-z0-9]+(-[a-z0-9]+)+$') "Invalid bug family for $id."
        Assert-Valid ($label.template_id -is [string] -and $label.template_id -cmatch '^template-[0-9]{3}$') "Invalid template ID for $id."
        Assert-Valid ($label.execution_group -is [string] -and $label.execution_group -cmatch '^execution-[0-9]{3}$') "Invalid execution group for $id."
        Assert-SplitOwner $familyOwners $label.bug_family $split 'bug family'
        Assert-SplitOwner $templateOwners $label.template_id $split 'template'
        Assert-SplitOwner $executionOwners $label.execution_group $split 'execution or rerun group'
        Assert-ReviewStatus $label.review_status $id
        Assert-Text $label.label_basis "$id label basis"
        Assert-TextList $label.acceptable_next_steps "$id next steps"

        if ($label.provenance.origin -ceq 'existing_fixture') {
            Assert-Fields $label.provenance @('origin', 'source_fixture') "$id provenance"
            Assert-Valid ($split -ceq 'development') "Existing rule fixture $id is outside development."
            Assert-Valid ($label.provenance.source_fixture -cmatch '^src/test/resources/fixtures/([a-zA-Z0-9_-]+/)*[a-zA-Z0-9_.-]+\.(log|xml)$') `
                "Invalid source fixture path for $id."
        } else {
            Assert-Fields $label.provenance @('origin') "$id provenance"
            Assert-Valid ($label.provenance.origin -ceq 'authored_synthetic' -and $label.synthetic) "Invalid provenance for $id."
        }

        if ($supported) {
            Assert-Text $label.expected_observation "$id expected observation"
            Assert-Valid ($label.citations -is [array] -and $label.citations.Count -gt 0) "Missing citations for $id."
            foreach ($citation in $label.citations) { Assert-Evidence $citation $cases[$id].Lines "$id citation" }
        } else {
            Assert-TextList $label.missing_information "$id missing information"
        }
        $allLabels.Add($label)
    }
    foreach ($id in $cases.Keys) {
        Assert-Valid ($null -ne $cases[$id].Label) "Missing label for '$id'."
    }

    $pairs = @{}
    $memberships = @{}
    foreach ($pair in @(Read-Json "$split/inputs/grouping-pairs.json")) {
        Assert-Fields $pair @('id', 'left_case', 'right_case') "$split grouping pair"
        Assert-Valid ($pair.id -is [string] -and $pair.id -cmatch '^pair-[0-9]{3}$') "Invalid grouping pair ID in $split."
        Assert-Valid (-not $pairOwners.ContainsKey($pair.id)) "Duplicate grouping pair ID '$($pair.id)'."
        $pairOwners[$pair.id] = $split
        Assert-Valid ($pair.left_case -is [string] -and $pair.left_case -cmatch '^case-[0-9]{3}$' -and
            $pair.right_case -is [string] -and $pair.right_case -cmatch '^case-[0-9]{3}$' -and
            $pair.left_case -cne $pair.right_case -and $cases.ContainsKey($pair.left_case) -and
            $cases.ContainsKey($pair.right_case)) "Grouping pair '$($pair.id)' must use two distinct cases in $split."
        $members = (@($pair.left_case, $pair.right_case) | Sort-Object) -join '|'
        Assert-Valid (-not $memberships.ContainsKey($members)) "Repeated grouping comparison for '$($pair.id)'."
        $memberships[$members] = $true
        $pairs[$pair.id] = $pair
    }
    $labeledPairs = @{}
    foreach ($label in @(Read-Json "$split/answer-key/grouping-pairs.json")) {
        Assert-Fields $label @('id', 'same_group', 'reason', 'left_evidence', 'right_evidence', 'review_status') "$split grouping label"
        $id = $label.id
        Assert-Valid ($id -is [string] -and $id -cmatch '^pair-[0-9]{3}$' -and $pairs.ContainsKey($id) -and
            -not $labeledPairs.ContainsKey($id)) "Missing pair input or duplicate grouping label '$id'."
        $labeledPairs[$id] = $true
        Assert-Valid ($label.same_group -is [bool]) "Invalid same_group label for $id."
        Assert-ReviewStatus $label.review_status $id
        Assert-Text $label.reason "$id grouping reason"
        $left = $cases[$pairs[$id].left_case]
        $right = $cases[$pairs[$id].right_case]
        if ($label.same_group) {
            Assert-Valid ($left.Label.expected_category -cne 'UNKNOWN' -and
                $left.Label.expected_category -ceq $right.Label.expected_category) "Incompatible categories for positive pair $id."
        }
        Assert-Evidence $label.left_evidence $left.Lines "$id left citation"
        Assert-Evidence $label.right_evidence $right.Lines "$id right citation"
    }
    Assert-Valid ($labeledPairs.Count -eq $pairs.Count) "Missing grouping label in $split."

    foreach ($file in Get-ChildItem -LiteralPath (Join-Path $root $split) -Recurse -File -Force) {
        $relative = $file.FullName.Substring($root.Length + 1).Replace('\', '/')
        Assert-Valid ($files.ContainsKey($relative)) "Unindexed file '$relative'."
    }
    $recorded = $manifest.splits.PSObject.Properties[$split].Value
    $caseIds = @($cases.Keys | Sort-Object)
    $pairIds = @($pairs.Keys | Sort-Object)
    Assert-Valid (($recorded.case_ids -join '|') -ceq ($caseIds -join '|')) "Manifest case IDs differ in $split."
    Assert-Valid (($recorded.grouping_pair_ids -join '|') -ceq ($pairIds -join '|')) "Manifest grouping IDs differ in $split."
    $counts = Get-Counts $labels $pairs.Count
    if (-not $updateManifest) { Assert-Counts $recorded $counts $split }
    $entry = [ordered]@{ case_ids = $caseIds; grouping_pair_ids = $pairIds }
    foreach ($key in $counts.Keys) { $entry[$key] = $counts[$key] }
    $splitStats[$split] = $entry
}

$allRows = $allLabels.ToArray()
Assert-SeededSplits $allRows $manifest.split_seed
$totals = Get-Counts $allRows $pairOwners.Count
if ($updateManifest) {
    $hashes = [ordered]@{}
    foreach ($path in $files.Keys | Sort-Object) { $hashes[$path] = $files[$path] }
    $manifest.splits = $splitStats
    $manifest.totals = $totals
    $manifest.files = $hashes
    if ($freeze) {
        $manifest.dataset_version = $FreezeVersion
        $manifest.review_state = 'frozen'
    }
    $json = ($manifest | ConvertTo-Json -Depth 12).Replace("`r`n", "`n") + "`n"
    $manifestPath = Join-Path $root 'manifest.json'
    $temporary = Join-Path $root ('.manifest-' + [guid]::NewGuid().ToString('N') + '.tmp')
    try {
        [IO.File]::WriteAllText($temporary, $json, $encoding)
        [IO.File]::Replace($temporary, $manifestPath, [NullString]::Value)
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    }
} else {
    Assert-Counts $manifest.totals $totals 'totals'
    Assert-Valid (@($manifest.files.PSObject.Properties).Count -eq $files.Count) 'Manifest file inventory size differs.'
    foreach ($path in $files.Keys) {
        $property = $manifest.files.PSObject.Properties[$path]
        Assert-Valid ($null -ne $property -and $property.Value -ceq $files[$path]) "SHA-256 mismatch for '$path'."
    }
}

Write-Output "Dataset $($manifest.dataset_version) [$($manifest.review_state)], split seed $($manifest.split_seed)"
foreach ($split in $splits) {
    $stats = $splitStats[$split]
    Write-Output ("{0}: {1} cases, {2} distinct bug families, {3} supported, {4} insufficient, {5} grouping pairs" -f
        $split, $stats.case_count, $stats.bug_family_count, $stats.sufficiency_counts.SUPPORTED,
        $stats.sufficiency_counts.INSUFFICIENT, $stats.grouping_pair_count)
    Write-Output ('  ' + (($categories | ForEach-Object { "$_=$($stats.category_counts[$_])" }) -join ', '))
    if ($ShowFamilies) {
        $allLabels | Where-Object { $caseOwners[$_.id] -ceq $split } |
            Group-Object -Property bug_family | Sort-Object Name |
            ForEach-Object { Write-Output "  $($_.Name): $($_.Count) cases" }
    }
}
Write-Output "Total: $($totals.case_count) cases ($($totals.synthetic_count) synthetic), $($totals.bug_family_count) distinct bug families, $($totals.grouping_pair_count) grouping pairs, $($files.Count) hashed files."
Write-Output ('  ' + (($categories | ForEach-Object { "$_=$($totals.category_counts[$_])" }) -join ', '))
if ($updateManifest) { Write-Output 'Manifest counts and SHA-256 hashes refreshed.' }
Write-Output 'Validation passed.'
