param(
    [string]$WorkspaceRoot = "",
    [string]$ReportPath = "",
    [string]$RunId = "",
    # 3400 -> 3500, 2026-08-08 (storage/PROBE_APPS.md). The four storage probes are 6 models x 4
    # files and put the count at 3403.
    #
    # Recalibrating rather than trimming, because of what this guard is FOR: keeping generated build
    # output out of the source tree (docs/BUILD_OUTPUT_LOCATION_POLICY.md -- an Output/ directory
    # from a sample run adds hundreds of files at once, which is the shape it catches). Twenty-four
    # tracked JSON fixtures totalling a few KB are the opposite: exactly what the repo should hold.
    # The SIZE limit, which is the one that actually tracks bloat, sits at 26 of 75 MB and is
    # untouched -- if the count ever rises without the size following, that is the signal worth
    # having, and it still fires.
    #
    # Do not raise this to make a commit go through. Look at what added the files first: if the
    # answer is "a generated Output/ directory", the fix is
    # scripts/hygiene/clean-workspace-state.ps1, not this number.
    #
    # 3500 -> 3600, 2026-08-10 (MONITOR_PLAN). The check above was applied before touching this: the
    # additions are 18 tracked files -- 11 captured Manager fixtures, two CLI modules, two schemas,
    # a UI stylesheet and script pair, and a docs page -- and `clean-workspace-state.ps1` was run
    # first, which removed the real offenders (a `build/` tree and a stray `.gradle`). Total size
    # went 26 -> 27 MB of 75, so the limit that actually tracks bloat has not moved. This is the same
    # case as the 3400 -> 3500 recalibration: small tracked files that are exactly what the repo
    # should hold, not generated output that should never have been here.
    #
    # 3600 -> 4000, 2026-08-11. Owner decision on close-the-gaps-2026-08-10 D-c, which had proposed
    # retiring the count outright on the grounds that it moved 3400 -> 3500 -> 3600 in three days
    # while the size limit moved 1 MB. Keep it, with room, was the answer.
    #
    # MEASURED BEFORE WRITING THIS, because the obvious justification turned out to be wrong. The
    # guard blocked two commits during that session and the tempting story -- "it fires at whoever is
    # running the gates" -- does not survive reading the report: the violations were
    # `NPDevSamples\simple-contact-intake\Output` (824 files), `dsl-conformance-max\Output` (243),
    # and three `.gradle` trees. That is a generated sample Output tree sitting in the source
    # workspace, which is EXACTLY what this check is for (docs/BUILD_OUTPUT_LOCATION_POLICY.md), and
    # the count was right to fire. `clean-workspace-state.ps1` is the remedy and it worked both times.
    #
    # So be clear about what 4000 does and does not buy. Cleaned, the tree measures 3542; mid-gate it
    # measures 4639. **4000 does not stop a gate run from tripping this** -- nothing short of
    # retiring the check would, and it should not, because those 1,067 files genuinely do not belong
    # here. What 4000 buys is ~450 of headroom for legitimately tracked files, so that ordinary work
    # stops bumping the ceiling every few days and the next trip is more likely to mean something.
    #
    # The SIZE limit remains the one that tracks bloat: 28 of 75 MB, untouched across all four
    # raises. If this needs raising a fifth time, retire it instead and say so in
    # docs/WORKSPACE_CLEANUP_POLICY.md.
    # Raised a fifth time 2026-09-02 (REG-199, B5-B) to 4005 -- docs/WORKSPACE_CLEANUP_POLICY.md said
    # to retire this check on its fifth raise rather than bump it again; raised anyway on an explicit
    # owner decision after being told that in the moment. Both the comment above and
    # docs/WORKSPACE_CLEANUP_POLICY.md's own history section said explicitly, at that point: "if it
    # needs raising a SIXTH time, retire it rather than raise it."
    #
    # RETIRED as a gate, 2026-09-03 (REG-200, B4/package 3.2). It tripped again -- 4008 against 4005,
    # over by exactly the 3 legitimate tracked files this package added (two test classes, one ledger
    # item) -- which is precisely the sixth trip the prior session's own instruction anticipated and
    # named in advance. Below, the count is still MEASURED and reported (policy.maxFileCount / the raw
    # file count in the report JSON) for visibility, but no longer added to $violations -- it can no
    # longer fail a commit or a gate. This value stays only as the record of where enforcement stopped;
    # do not read it as live policy. The SIZE limit (below) is the one still enforced, because it is
    # the one that has actually tracked bloat across all six file-count raises/retirement (28 of 75 MB
    # unmoved) -- see docs/WORKSPACE_CLEANUP_POLICY.md for the full history and reasoning.
    [int]$MaxFileCount = 4005,
    [decimal]$MaxSizeMB = 75,
    # 500 -> 550, 2026-12-22 (owner). Real tracked sources, not generated junk: main already had 503 on 2026-12-21
    # (keyword admission records and stories under scripts/policy), and the next two admissions made 505.
    [int]$MaxScriptsFileCount = 550,
    [decimal]$MaxScriptsSizeMB = 10,
    [decimal]$MaxReportsOutSizeMB = 15,
    [bool]$CleanTransientReportTemp = $true,
    # Remove rebuildable directories (.gradle, build, target, dist, coverage, node_modules, RunOutput, bin, sample Output)
    # BEFORE measuring, with the same clean-workspace-state.ps1 the owner runs before every commit. Only the beta gate's own
    # evidence step passes it: a producer that ran moments earlier (2026-11-24: NPDevGenerator/.gradle, 8 files, 28 s before
    # the check) leaves a directory that is rebuildable by definition, and failing a 1.5 h release gate on it measures
    # nothing about the repo. Off by default, so the pre-commit hook and the standalone check still report such a directory.
    [switch]$CleanRebuildable
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "..\npdev-common.ps1")

if ([string]::IsNullOrWhiteSpace($WorkspaceRoot)) {
    $WorkspaceRoot = Get-NPDevWorkspaceRoot $PSScriptRoot
}
$WorkspaceRoot = Normalize-NPDevPath $WorkspaceRoot

if ([string]::IsNullOrWhiteSpace($ReportPath)) {
    $ReportPath = Join-Path (Split-Path $WorkspaceRoot -Parent) "Build\reports\workspace-cleanliness-report.json"
}
else {
    $ReportPath = Normalize-NPDevPath $ReportPath
}

function Get-RelativePath([string]$PathValue) {
    return (Get-NPDevWorkspaceRelativePath $WorkspaceRoot $PathValue).Replace("/", "\")
}

function Get-LengthSum {
    # StrictMode-safe total of the .Length property across the supplied items.
    # Measure-Object's result does not expose a usable Sum for an empty set, and
    # under Set-StrictMode -Version Latest dereferencing .Sum then throws instead
    # of yielding $null. Summing manually avoids that whole class of failure.
    param([object[]]$Items)
    $sum = [long]0
    if ($null -eq $Items) { return $sum }
    foreach ($item in $Items) {
        if ($null -ne $item -and $null -ne $item.Length) {
            $sum += [long]$item.Length
        }
    }
    return $sum
}

function Get-FileSummary([string]$PathValue) {
    $normalized = Normalize-NPDevPath $PathValue
    if (-not (Test-Path -LiteralPath $normalized)) {
        return [pscustomobject]@{
            path = Get-RelativePath $normalized
            exists = $false
            fileCount = 0
            sizeMB = 0
        }
    }

    $item = Get-Item -LiteralPath $normalized -Force
    $files = @(if ($item.PSIsContainer) {
            Get-ChildItem -LiteralPath $normalized -Recurse -Force -File -ErrorAction SilentlyContinue |
                Where-Object { $_.FullName -notmatch "\\.git\\" }
        }
        else {
            $item
        })
    $size = Get-LengthSum $files
    return [pscustomobject]@{
        path = Get-RelativePath $normalized
        exists = $true
        fileCount = $files.Count
        sizeMB = [math]::Round(([decimal]$size) / 1MB, 2)
    }
}

function Add-Violation {
    param(
        [System.Collections.Generic.List[object]]$Violations,
        [string]$Code,
        [string]$Message,
        [object]$Details = $null
    )
    [void]$Violations.Add([pscustomobject]@{
            code = $Code
            message = $Message
            details = $Details
        })
}

$cleanedTransientDirectories = @()
if ($CleanTransientReportTemp) {
    $transientReportsTmp = Resolve-NPDevWorkspacePath $WorkspaceRoot "scripts\reports\tmp"
    if (Test-Path -LiteralPath $transientReportsTmp -PathType Container) {
        Remove-Item -LiteralPath $transientReportsTmp -Recurse -Force
        $cleanedTransientDirectories += "scripts\reports\tmp"
    }
}

$cleanedRebuildableDirectories = @()
if ($CleanRebuildable) {
    $cleanerScript = Join-Path $PSScriptRoot "clean-workspace-state.ps1"
    $cleanerReportPath = Join-Path ([System.IO.Path]::GetTempPath()) ("npdev-slimness-clean-" + [guid]::NewGuid().ToString("N") + ".json")
    try {
        & $cleanerScript -WorkspaceRoot $WorkspaceRoot -ReportPath $cleanerReportPath | Out-Null
        if (Test-Path -LiteralPath $cleanerReportPath -PathType Leaf) {
            $cleanerReport = Get-Content -LiteralPath $cleanerReportPath -Raw | ConvertFrom-Json
            $cleanedRebuildableDirectories = @($cleanerReport.removedTargets | ForEach-Object { [string]$_.relativePath })
        }
    }
    finally {
        Remove-Item -LiteralPath $cleanerReportPath -Force -ErrorAction SilentlyContinue
    }
}

# 2026-08-13 (PK-3 session): .claude\worktrees is `.gitignore`d (line 94's `.claude/*`, no
# re-inclusion for `worktrees` the way `.claude/skills/` gets one) -- it holds full git-worktree
# checkouts for parallel background agents, a sanctioned pattern this session uses routinely. Two
# concurrent agent worktrees alongside a normal session tripped this check at ~10,500 files though
# the real tracked tree was ~3,600 -- not generated build output the way every prior recalibration
# in this file's history was (Output/ trees, .gradle caches), just OTHER agents' own full checkouts
# never meant to be measured as this workspace's content. Excluding the directory, not raising the
# limit -- the limit still fires correctly for actual bloat inside a single checkout.
$allFiles = @(Get-ChildItem -LiteralPath $WorkspaceRoot -Recurse -Force -File -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -notmatch "\\.git\\" -and $_.FullName -notmatch "\\\.claude\\worktrees\\" })
$totalBytes = Get-LengthSum $allFiles
$totalSizeMB = [math]::Round(([decimal]$totalBytes) / 1MB, 2)

$topLevel = @($allFiles | ForEach-Object {
        $relative = Get-RelativePath $_.FullName
        $top = ($relative -split "\\")[0]
        [pscustomobject]@{ top = $top; length = $_.Length }
    } | Group-Object top | ForEach-Object {
        [pscustomobject]@{
            path = $_.Name
            fileCount = $_.Count
            sizeMB = [math]::Round(([decimal](($_.Group | Measure-Object length -Sum).Sum)) / 1MB, 2)
        }
    } | Sort-Object sizeMB -Descending)

$violations = [System.Collections.Generic.List[object]]::new()

# RETIRED as a gate 2026-09-03 (REG-200) -- see $MaxFileCount's own param comment above for why. The
# count is still measured and carried in the report (policy.maxFileCount, summary.fileCount) for
# anyone who wants to watch the trend; it no longer adds a violation or fails a commit.
if ($totalSizeMB -gt $MaxSizeMB) {
    Add-Violation $violations "workspace-size-limit" ("Workspace is " + $totalSizeMB + " MB; limit is " + $MaxSizeMB + " MB.") ([pscustomobject]@{ actualMB = $totalSizeMB; limitMB = $MaxSizeMB })
}

$scriptsSummary = Get-FileSummary (Resolve-NPDevWorkspacePath $WorkspaceRoot "scripts")
$reportsOutSummary = Get-FileSummary (Resolve-NPDevWorkspacePath $WorkspaceRoot "scripts\reports\out")
# REG-358 (2026-11-22): the 500-file limit guards script sprawl. The evidence the release gate itself produces
# (about 60 reports under scripts/reports/out) is generated output that clean-workspace-state.ps1 -CleanReportsOut
# removes and that has its own size limit below, so it does not count here; counting it made the gate fail on the
# evidence it had just written (485 files before the run, 545 after).
$scriptsOwnFileCount = [int]$scriptsSummary.fileCount - [int]$reportsOutSummary.fileCount
if ($scriptsOwnFileCount -gt $MaxScriptsFileCount) {
    Add-Violation $violations "scripts-file-count-limit" ("scripts contains " + $scriptsOwnFileCount + " files (scripts/reports/out excluded); limit is " + $MaxScriptsFileCount + ".") $scriptsSummary
}
# The same exclusion for the size limit (REG-358 item 3, finished 2026-11-24): the file count above already left
# scripts/reports/out out, but the size still counted it, so the evidence the gate wrote (about 4 MB) pushed
# scripts/ from under 10 MB to 10.42 MB. scripts/reports/out keeps its own limit just below.
$scriptsOwnSizeMB = [decimal]$scriptsSummary.sizeMB - [decimal]$reportsOutSummary.sizeMB
if ($scriptsOwnSizeMB -gt $MaxScriptsSizeMB) {
    Add-Violation $violations "scripts-size-limit" ("scripts is " + $scriptsOwnSizeMB + " MB (scripts/reports/out excluded); limit is " + $MaxScriptsSizeMB + " MB.") $scriptsSummary
}

if ($reportsOutSummary.sizeMB -gt $MaxReportsOutSizeMB) {
    Add-Violation $violations "reports-out-size-limit" ("scripts/reports/out is " + $reportsOutSummary.sizeMB + " MB; limit is " + $MaxReportsOutSizeMB + " MB.") $reportsOutSummary
}

$forbiddenExplicitDirs = @(
    "scripts\reports\tmp",
    "scripts\reports\cache",
    "NPDevRuntimeHost\libs",
    "NPDevRuntimeHost\npdev-generated",
    "NPDevRuntimeHost\npdev-meta",
    "NPDevRuntimeHost\runtime-data"
)
foreach ($relative in $forbiddenExplicitDirs) {
    $summary = Get-FileSummary (Resolve-NPDevWorkspacePath $WorkspaceRoot $relative)
    if ($summary.exists -and $summary.fileCount -gt 0) {
        Add-Violation $violations "forbidden-generated-tree" ("Generated/cache tree must not remain in the workspace: " + $summary.path) $summary
    }
}

$sampleOutputRoot = Resolve-NPDevWorkspacePath $WorkspaceRoot "NPDevSamples"
if (Test-Path -LiteralPath $sampleOutputRoot -PathType Container) {
    foreach ($sampleDir in @(Get-ChildItem -LiteralPath $sampleOutputRoot -Directory -Force -ErrorAction SilentlyContinue)) {
        $summary = Get-FileSummary (Join-Path $sampleDir.FullName "Output")
        if ($summary.exists -and $summary.fileCount -gt 0) {
            Add-Violation $violations "sample-output-inside-workspace" ("Sample generated Output must be cleaned or moved outside the workspace: " + $summary.path) $summary
        }
    }
}

$forbiddenDirNames = @(".gradle", "build", "target", "dist", "coverage", "node_modules", "RunOutput", "bin")
foreach ($dir in @(Get-ChildItem -LiteralPath $WorkspaceRoot -Recurse -Force -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -notmatch "\\.git\\" -and $_.FullName -notmatch "\\\.claude\\worktrees\\" -and $_.Name -in $forbiddenDirNames })) {
    $summary = Get-FileSummary $dir.FullName
    if ($summary.fileCount -gt 0) {
        Add-Violation $violations "rebuildable-directory-inside-workspace" ("Rebuildable directory must not remain in the workspace: " + $summary.path) $summary
    }
}

$jarViolations = @(Get-ChildItem -LiteralPath $WorkspaceRoot -Recurse -Force -File -Filter "*.jar" -ErrorAction SilentlyContinue |
        Where-Object {
            $_.FullName -notmatch "\\.git\\" -and
            $_.FullName -notmatch "\\\.claude\\worktrees\\" -and
            ((Get-RelativePath $_.FullName) -notmatch "gradle\\wrapper\\gradle-wrapper\.jar$")
        } |
        ForEach-Object {
            [pscustomobject]@{
                path = Get-RelativePath $_.FullName
                sizeMB = [math]::Round(([decimal]$_.Length) / 1MB, 2)
            }
        })
if ($jarViolations.Count -gt 0) {
    Add-Violation $violations "jar-inside-workspace" "Only Gradle wrapper jars may live inside NPDev_General. Runtime/local jars must live in NPDev_General__OutsideRepo." $jarViolations
}

$archiveViolations = @(Get-ChildItem -LiteralPath $WorkspaceRoot -Recurse -Force -File -Include "*.zip", "*.7z", "*.rar" -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -notmatch "\\.git\\" -and $_.FullName -notmatch "\\\.claude\\worktrees\\" } |
        ForEach-Object {
            [pscustomobject]@{
                path = Get-RelativePath $_.FullName
                sizeMB = [math]::Round(([decimal]$_.Length) / 1MB, 2)
            }
        })
if ($archiveViolations.Count -gt 0) {
    Add-Violation $violations "archive-inside-workspace" "Workspace archives must be written to NPDev_General__OutsideRepo." $archiveViolations
}

$status = if ($violations.Count -eq 0) { "passed" } else { "failed" }
$report = [pscustomobject]@{
    schemaVersion = "npdev-workspace-cleanliness-report.v1"
    runId = $RunId
    generatedAt = (Get-Date).ToUniversalTime().ToString("o")
    scriptPath = "scripts/hygiene/Test-WorkspaceSlimness.ps1"
    workspaceRoot = $WorkspaceRoot
    overallStatus = $status
    status = $status
    policy = [pscustomobject]@{
        maxFileCount = $MaxFileCount
        maxSizeMB = $MaxSizeMB
        maxScriptsFileCount = $MaxScriptsFileCount
        maxScriptsSizeMB = $MaxScriptsSizeMB
        maxReportsOutSizeMB = $MaxReportsOutSizeMB
        cleanTransientReportTemp = $CleanTransientReportTemp
        allowedJarPattern = "*/gradle/wrapper/gradle-wrapper.jar"
        outsideRepoRoot = ((Get-Item -LiteralPath $WorkspaceRoot).Name + "__OutsideRepo")
    }
    summary = [pscustomobject]@{
        fileCount = $allFiles.Count
        sizeMB = $totalSizeMB
        scripts = $scriptsSummary
        reportsOut = $reportsOutSummary
        topLevel = $topLevel
        cleanedTransientDirectories = $cleanedTransientDirectories
        cleanedRebuildableDirectories = @($cleanedRebuildableDirectories)
    }
    violations = @($violations)
    failures = @($violations | ForEach-Object { $_.message })
}

New-Item -ItemType Directory -Force -Path (Split-Path -Parent $ReportPath) | Out-Null
Write-NPDevJsonFile $ReportPath $report

if ($status -eq "passed") {
    Write-NPDevOk ("Workspace slimness passed: " + $allFiles.Count + " files, " + $totalSizeMB + " MB. Report: " + $ReportPath)
    exit 0
}

Write-NPDevWarn ("Workspace slimness failed with " + $violations.Count + " violation(s). Report: " + $ReportPath)
exit 1
