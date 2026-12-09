<#
.SYNOPSIS
  Emit verification.html + verification.json for a generated app -- a READ-ONLY panel answering
  "what checks does this app have, when did each last run, and what did it say."

.DESCRIPTION
  VERIFICATION_PANEL_AND_PROBE_PLAN 2026-08-27 Phase 4. The EMITTED-APP half of the panel contract:
  the app's own verification inventory, in the SAME npdev-verification-panel.v1 shape the NPDev repo
  emits (npdev_panel.py), rendered as a self-contained page.

  S5.3 WAS "read-only, forever, no exceptions" -- a verification page served over HTTP is exactly
  the shape of remote-code-execution if it can run scripts. That boundary was DELIBERATELY LIFTED,
  not quietly bypassed: `ControlPanelHealthController` (NPDevRuntimeHost) now exposes exactly THREE
  fixed, individually-reviewed, read-only `_ops` scripts (Status-App.ps1, Status-Environment.ps1,
  Check-Provenance.ps1 -- see that class's own javadoc for why each was chosen and everything else
  was excluded, including two that looked safe by name and were not) behind SUPERUSER auth, a
  request-proof hardcoded allowlist, and a bounded timeout. This page's baked-in JSON blob is still
  emitted (the page still works with the app stopped, still answers "why is it down" from
  LAST-KNOWN state with zero network calls) -- what changed is that the three allowlisted items ALSO
  get a live Run/Stop/View-log surface, wired to that controller, visible only once the page
  confirms (via a 200 from /api/admin/health/items) that the signed-in session is SUPERUSER.
  Every OTHER item on this page remains exactly as read-only as before: runnable stays false, and
  nothing about this page can ever reach a script outside that fixed three-item allowlist.

  Boundary (S5.1): writes ONLY into the App module's src/main/resources/static (NOT npdev-generated/,
  which the runtime strict-execution validator hashes) -- while we do not write anything to
  npdev-generated/, this page's static JSON is expected to look like the other hand-emitted pages and
  respect the same boundary.

.EXAMPLE
  & 'D:\WorkSpace\NPDev\NPDev_General\scripts\appgen\New-VerificationPanelPage.ps1' `
    -StaticDir 'D:\WorkSpace\NPDev\Build\<app>\App\src\main\resources\static' `
    -OpsDir 'D:\WorkSpace\NPDev\Build\<app>\_ops' `
    -AppId '<app>'
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)][string]$StaticDir,
  [Parameter(Mandatory = $true)][string]$OpsDir,
  [string]$AppId = ''
)
$ErrorActionPreference = 'Stop'

New-Item -ItemType Directory -Force -Path $StaticDir | Out-Null

# ---------------------------------------------------------------------------------------------
# Build the inventory (S5.2) from the app's own _ops: the emitted operations (category
# check-script) and the browser routines under explorations/ (category browser-routine), each with
# its last-known run from exploration-runs/runs.jsonl when one exists. Read-only: every item has
# runnable=false.
# ---------------------------------------------------------------------------------------------

function ConvertTo-VerificationId([string]$value) {
  return ($value -replace '[^A-Za-z0-9_-]', '-')
}

function Get-HumanName([string]$id) {
  # kebab/camel -> 'Spaced Label' for the panel's first column. Deterministic; never stored.
  # -creplace: the case-insensitive -replace matched every letter pair ("BuildApp" -> "B ui ld A pp")
  $spaced = $id -creplace '([a-z0-9])([A-Z])', '$1 $2' -replace '[-_]', ' ' -replace '\s+', ' '
  $spaced = $spaced.Trim()
  if (-not $spaced) { return $id }
  if ($spaced -ceq $spaced.ToLower()) { return ($spaced.Substring(0,1).ToUpper() + $spaced.Substring(1)) }
  # already has capitals (camelCase) -- keep as is
  return $spaced
}

# S5.3 lift: the ONLY filenames ControlPanelHealthController.java will ever execute (see its own
# javadoc for why these three and no others). This list must be kept in lockstep with that class's
# RUNNABLE_SCRIPTS map -- both are hardcoded on purpose, independently, so neither can drift into
# allowlisting a script the other side never reviewed.
$HealthRunnableScripts = @{
  'Status-App.ps1' = 'status-app'
  'Status-Environment.ps1' = 'status-environment'
  'Check-Provenance.ps1' = 'check-provenance'
}

$items = [System.Collections.Generic.List[object]]::new()

# --- emitted operations (check-script) ---------------------------------------------
if (Test-Path -LiteralPath $OpsDir) {
  Get-ChildItem -LiteralPath $OpsDir -Filter '*.ps1' -File -ErrorAction SilentlyContinue |
    Sort-Object Name | ForEach-Object {
    $id = ConvertTo-VerificationId $_.BaseName
    $healthId = $HealthRunnableScripts[$_.Name]
    $runnable = $null -ne $healthId
    $description = if ($runnable) {
      "Emitted app operation _ops\$($_.Name); read-only self-check, live Run/Stop/View-log available above when signed in as Super User."
    } else {
      "Emitted app operation _ops\$($_.Name); read-only here (re-run via the generated Run/Start/Stop scripts, never from this page)."
    }
    $items.Add([ordered]@{
      id = $id
      name = (Get-HumanName $_.BaseName)
      description = $description
      category = 'check-script'
      tier = $null
      command = $_.Name
      runnable = $runnable
      healthId = $healthId
      maxStaleness = $null
      lastRun = $null
    })
  }
}

# --- browser routines (browser-routine), with last-known result ---------------------
$runs = @()
$runsPath = Join-Path $OpsDir 'exploration-runs\runs.jsonl'
if (Test-Path -LiteralPath $runsPath) {
  try {
    $runs = Get-Content -LiteralPath $runsPath -ErrorAction Stop |
      Where-Object { $_.Trim() } | ForEach-Object { $_ | ConvertFrom-Json } |
      Sort-Object -Property startedAt
  } catch {
    $runs = @()  # a malformed/partial runs.jsonl must not fail the whole panel emit
  }
}

$routinesDir = Join-Path $OpsDir 'explorations'
if (Test-Path -LiteralPath $routinesDir) {
  Get-ChildItem -LiteralPath $routinesDir -Filter '*.json' -File -ErrorAction SilentlyContinue |
    Sort-Object Name | ForEach-Object {
    $id = ConvertTo-VerificationId $_.BaseName
    $routineName = $_.Name   # exploration FILENAME, captured from the outer ForEach-Object scope
    $scenario = $_.BaseName
    # Match runs whose definition.path basename equals this exploration file, OR whose scenarioName
    # equals it (an old app records scenarioName only). Take the most recent run.
    $latest = @($runs | Where-Object {
        $path = if ($_.definition) { [string]$_.definition.path } else { '' }
        ($path -replace '.*[\\/]', '') -eq $routineName -or
          ($_.definition -and $_.definition.scenarioName -eq $scenario)
      } | Select-Object -Last 1)

    $lastRun = $null
    if ($latest.Count -gt 0) {
      $run = $latest[0]
      $runResult = switch ($run.status) {
        'passed' { 'passed' }
        'failed' { 'failed' }
        'running' { 'running' }
        { $_ -in @('skipped','cancelled') } { $_ }
        default { 'skipped' }
      }
      $lastRun = [ordered]@{
        startedAt = if ($run.startedAt) { $run.startedAt } else { (Get-Date).ToString('o') }
        result = $runResult
        durationSeconds = if ($null -ne $run.durationMs) { [math]::Round($run.durationMs / 1000.0, 2) } else { $null }
        commit = $null
        reportPath = $null
        logPath = $null
      }
    }

    $items.Add([ordered]@{
      id = $id
      name = (Get-HumanName $_.BaseName)
      description = "Browser routine _ops\explorations\$($_.Name); last-known result read from exploration-runs/runs.jsonl at emit time."
      category = 'browser-routine'
      tier = $null
      command = $null
      runnable = $false
      maxStaleness = $null
      lastRun = $lastRun
    })
  }
}

$document = [ordered]@{
  schemaVersion = 'npdev-verification-panel.v1'
  generatedAt = (Get-Date).ToUniversalTime().ToString('o')
  subject = [ordered]@{
    kind = 'generated-app'
    name = $AppId
    root = $null   # REG-375: a static file anyone can fetch must not name a folder on the build machine.
    commit = $null
  }
  items = $items
}

$json = $document | ConvertTo-Json -Depth 20

# ---------------------------------------------------------------------------------------------
# Emit the machine-readable document AND the page: still self-contained and fully usable with zero
# network calls (the baked-in blob), now ALSO polling ControlPanelHealthController for the three
# allowlisted items when the viewer turns out to be signed in as Super User.
# ---------------------------------------------------------------------------------------------
Set-Content -LiteralPath (Join-Path $StaticDir 'verification.json') -Value $json -Encoding UTF8

# Escape for embedding inside a <script> string in the HTML (a literal '</script>' inside JSON would
# terminate the tag). Also replace any literal form-feed/newline chars JSON may contain.
$jsBlob = ($json -replace '<', '\u003c' -replace '\u2028', '\u2028' -replace '\u2029', '\u2029')

# LOTE 3 / S0b: ONE source for this page -- the template the Python port (npdev_static_pages.py) also reads.
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\verification.html.tpl')

$html = $tpl.Replace('__APP__', $AppId).Replace('__BLOB__', $jsBlob)
Set-Content -LiteralPath (Join-Path $StaticDir 'verification.html') -Value $html -Encoding UTF8