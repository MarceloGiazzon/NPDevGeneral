<#
.SYNOPSIS
  Reusable one-command builder for any AppGen FinalApp definition.

.DESCRIPTION
  Generalized from the verified Claude Support Desk builder. Given an app folder that
  contains a `definition\` directory (config.json, model.json, db.definition.json,
  optional capabilities\, input\, smoke-plan.json), this script:
    1. Reads app identity (name, port, api key, profiles) from definition\config.json.
    2. Stages the definition (model + capabilities side by side, as the generator expects).
    3. Patches the staged config/model to absolute, outside-repo output paths.
    4. Calls the prepared NPDev generator runtime (direct Java; no Gradle).
    5. Resolves the RuntimeHost libs the app compiles against (prebuilt staging folder).
    6. Emits a self-contained _ops toolbox (Build/Start/Stop/Status/Test/Pack) that reads
       app-plan.json and runs with no arguments.

  Per-app smoke flow is data-driven: place a `definition\smoke-plan.json` describing the
  GET checks and the flow/payload POST steps to exercise.

.EXAMPLE
  # From an app's thin wrapper:
  & '..\_shared\Build-NpdevApp.ps1' -AppFolder $PSScriptRoot

.NOTES
  Output goes to <Build root>\generated-finalapps\<scenario.name> (Get-NPDevBuildRoot: NPDEV_BUILD_ROOT,
  else <repo-parent>\Build)
  (never inside the NPDev_General source repo).
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)]
  [string]$AppFolder,
  # Portable default (REG-144): resolved from $PSScriptRoot below rather than hardcoded to the
  # author's D:\ layout -- this script lives at <repo>/scripts/appgen/, so the repo root is two
  # levels up, correct under any clone name. The AppGen/Build defaults below are deliberately NOT
  # derived: they point outside the repo, into a layout that is genuinely per-machine.
  [string]$ProductRepo = '',
  # OPS-7 (REG-144): empty = resolved below from the shared helpers / repo layout, never from a
  # drive letter. RuntimeCurrent -> <repo-parent>\Definitions\AppGen\generator-runtime\current;
  # BuildRoot -> <Get-NPDevBuildRoot>\generated-finalapps; RuntimeHostLibsDir ->
  # Get-NPDevRuntimeHostLibsDir (NPDEV_RUNTIMEHOST_LIBS_DIR, else <Build root>\runtimehost-libs).
  [string]$RuntimeCurrent = '',
  [string]$BuildRoot = '',
  [string]$RuntimeHostLibsDir = '',
  [switch]$GenerateOnly,
  [switch]$SkipRuntimeHostLibs,
  # LNCH-1 P6 (task 6.2c). -PlanOnly: compute + print the migration plan (SAFE items plainly,
  # DESTRUCTIVE items with a red banner and the copyable ack token), then exit -- before the
  # web-asset/ops-toolbox/info-page steps -- with a script-friendly exit code (1 if any destructive
  # item is present, 0 otherwise). A full generation pass still happens (cheap, local, touches
  # nothing live) -- see this switch's usage below for why an honest plan needs one anyway.
  # SER-P9.2: this is the OFFLINE estimate -- model vs. the PREVIOUS MODEL, no database contacted, no
  # row counts, safe to run with nothing deployed yet. Kept deliberately (not part of the SER-P9.1
  # dead-lineage retirement) because that offline capability has no live-database equivalent.
  # Contrast -ImpactOnly (SER-P6.4): model vs. the LIVE DATABASE -- the truth, with real row counts,
  # but the target must already be reachable. Use -PlanOnly for a quick pre-authoring sanity check;
  # use -ImpactOnly before an actual deploy.
  [switch]$PlanOnly,
  # -Upgrade: same plan computation/printing as -PlanOnly, but does NOT exit early -- the script
  # continues through its normal steps (this IS the real upgrade). Additionally captures the
  # PREVIOUS FinalApp output's canonical compiled-model.json before the wipe below destroys it,
  # threads it into the generator as --previousCompiledModel so the plan is a real diff (not a
  # fresh-install plan), and echoes migration-plan.json outside the wiped tree so it survives the
  # NEXT wipe too.
  [switch]$Upgrade,
  # SER-P6.4 (Surface 2). -ImpactOnly: build the jar, then run it ONCE against the app's configured
  # live database with npdev.schema.lifecycle.mode=REPORT_ONLY. Prints the impact table (what will
  # change, how many rows) and EXITS with the app's verdict code (0 safe/no-changes, 2 needs-attention,
  # 3 destructive) WITHOUT applying anything. Contrast with -PlanOnly = model-vs-previous-MODEL
  # (offline, no DB needed); -ImpactOnly = model-vs-LIVE-DATABASE (the GeneXus impact; the target
  # database must already be reachable -- this script does not start it for you).
  [switch]$ImpactOnly,
  # 3.2 (B4 migrate-only + progress-aware waiting): -MigrateOnly builds the jar, then runs it ONCE
  # with npdev.schema.lifecycle.mode=MIGRATE_ONLY -- the schema lifecycle runs for real (unlike
  # -ImpactOnly's REPORT_ONLY, which writes nothing) and the process exits before the web server
  # binds a port, whether it succeeded (exit 0) or a boundary refused it (non-zero -- see stdout for
  # the B4/B5/... diagnostic). This is the production answer to B4: run it as a one-shot job (a K8s
  # init/Job container, a CI deploy step) BEFORE any serving instance boots, so no instance ever
  # contends the migration lock with another one in a correctly-ordered deployment.
  [switch]$MigrateOnly,
  # S17b Secrets Manager consumer wiring: when a `db/<SecretEnv>/<AppId>` credential is stored in
  # the OS keyring (NPDev Manager's Secrets tab / `npdev-manager --set-secret-env db <env> <id>`),
  # it is preferred over `db.definition.json`'s own plaintext `database.password` when resolving
  # what goes into resolved-db-plan.json. Defaults to 'dev' since a local AppGen build is the
  # common case; pass -SecretEnv staging/prod for a build tied to a non-dev credential.
  [string]$SecretEnv = 'dev',
  # -AcknowledgeDestructive <token>: threads the token into the generator's new
  # --destructiveAcknowledgment flag (LNCH-1 P6 task 6.2b), landing it verbatim in the generated
  # manifest's destructiveAcknowledgment key -- the value SchemaLifecycleExecutor's Phase 4
  # destructive-path token check reads at boot. Independent of -PlanOnly/-Upgrade (a plain build
  # with just this parameter also threads the token; no plan is computed unless -PlanOnly/-Upgrade
  # is also passed).
  [string]$AcknowledgeDestructive
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($ProductRepo)) {
  $ProductRepo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}

# OPS-7: resolve the three roots by CALLING the shared helpers in a child scope -- npdev-common.ps1
# sets Set-StrictMode -Version Latest at file scope and this script deliberately does not run under
# it (see the comment further down), so the dot-source must not leak out of this block.
if ([string]::IsNullOrWhiteSpace($BuildRoot) -or [string]::IsNullOrWhiteSpace($RuntimeHostLibsDir)) {
  $sharedRoots = & {
    . (Join-Path $ProductRepo 'scripts\npdev-common.ps1')
    [pscustomobject]@{ Build = (Get-NPDevBuildRoot $ProductRepo); Libs = (Get-NPDevRuntimeHostLibsDir $ProductRepo) }
  }
  if ([string]::IsNullOrWhiteSpace($BuildRoot)) { $BuildRoot = Join-Path $sharedRoots.Build 'generated-finalapps' }
  if ([string]::IsNullOrWhiteSpace($RuntimeHostLibsDir)) { $RuntimeHostLibsDir = $sharedRoots.Libs }
}
if ([string]::IsNullOrWhiteSpace($RuntimeCurrent)) {
  $appGenRoot = & { . (Join-Path $ProductRepo 'scripts\npdev-common.ps1'); Get-NPDevDefinitionDir $ProductRepo 'AppGen' }
  $RuntimeCurrent = Join-Path $appGenRoot 'generator-runtime\current'
}

function Write-Step { param([string]$m) Write-Host "[$(Get-Date -Format 'HH:mm:ss')] $m" }
function Read-JsonFile {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path)) { throw "JSON file not found: $Path" }
  Get-Content -LiteralPath $Path -Raw | ConvertFrom-Json -Depth 100
}
function Write-JsonFile {
  # -AsArray (REG-189): opt-in only, so every other manifest this shared helper writes for
  # Build-NpdevApp.ps1/Build-ClaudeApp.ps1 keeps its existing shape. Without it, PowerShell's
  # ConvertTo-Json unrolls a one-element array through the pipeline into a bare object -- callers
  # that write a manifest meant to always be a JSON array (list-of-N, N can legitimately be 1)
  # must pass this switch, or a reader gets `{...}` instead of `[{...}]` with no error anywhere.
  param([object]$Value, [string]$Path, [switch]$AsArray)
  $parent = Split-Path -Parent $Path
  if (-not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
  if ($AsArray) {
    $Value | ConvertTo-Json -Depth 100 -AsArray | Set-Content -LiteralPath $Path -Encoding UTF8
  } else {
    $Value | ConvertTo-Json -Depth 100 | Set-Content -LiteralPath $Path -Encoding UTF8
  }
}
function Set-JsonProp {
  param([object]$Object, [string]$Name, [object]$Value)
  if ($null -ne $Object) { $Object | Add-Member -NotePropertyName $Name -NotePropertyValue $Value -Force }
}
# REG-111 (Fast Lane plan item 4b/A2): same sidecar shape `npdev run app` already writes
# (npdev-run-app-progress.json: schemaVersion/phase/updatedAt/pid, GENERATE/BUILD/BOOT/READY
# vocabulary) -- so one file, at the app root, can be tailed across all three entry points
# regardless of which one a caller used. Best-effort: a write failure never fails the run.
function Write-NpdevRunAppProgress {
  param([string]$AppRoot, [string]$Phase)
  try {
    New-Item -ItemType Directory -Force -Path $AppRoot | Out-Null
    $payload = [ordered]@{
      schemaVersion = 'npdev-run-app-progress.v1'
      phase         = $Phase
      updatedAt     = (Get-Date).ToUniversalTime().ToString('o')
      pid           = $PID
    }
    ($payload | ConvertTo-Json) | Set-Content -LiteralPath (Join-Path $AppRoot 'npdev-run-app-progress.json') -Encoding UTF8
  } catch { }
}

# LNCH-1 P6 (task 6.2c). Renders a migration-plan.json object (MigrationPlanEmitter's schema --
# see NPDevContract\schemas\migration-plan.schema.json) as a readable console table: SAFE items
# plainly, DESTRUCTIVE items behind a visible red banner with the copyable ack token clearly
# labeled, per the plan's explicit ask ("the person running the upgrade must be able to see the
# full plan ... before anything touches the database").
function Write-MigrationPlanTable {
  param([Parameter(Mandatory = $true)][object]$PlanObj)

  Write-Host ''
  Write-Host '================ NPDev Migration Plan =================' -ForegroundColor Cyan
  if ($PlanObj.freshInstall) {
    Write-Host 'Fresh install -- no previous compiled model to diff against.'
  } else {
    Write-Host "From fingerprint : $($PlanObj.fromFingerprint)"
  }
  Write-Host "To fingerprint   : $($PlanObj.toFingerprint)"

  $items = @($PlanObj.items)
  if ($items.Count -eq 0) {
    Write-Host ''
    Write-Host 'No changes.' -ForegroundColor Green
    Write-Host '========================================================' -ForegroundColor Cyan
    return
  }

  # LNCH-1 remediation R6 (F7): non-fatal stale-marker warnings (exit code unchanged).
  $warnings = @($PlanObj.warnings)
  if ($warnings.Count -gt 0) {
    Write-Host ''
    Write-Host "WARNINGS ($($warnings.Count)):" -ForegroundColor Yellow
    foreach ($w in $warnings) {
      Write-Host "  ! $w" -ForegroundColor Yellow
    }
  }

  $safeItems = @($items | Where-Object { -not $_.destructive })
  $destructiveItems = @($items | Where-Object { $_.destructive })

  if ($safeItems.Count -gt 0) {
    Write-Host ''
    Write-Host "SAFE changes ($($safeItems.Count)):" -ForegroundColor Green
    foreach ($item in $safeItems) {
      Write-Host "  [$($item.kind)] $($item.description)"
    }
  }

  if ($destructiveItems.Count -gt 0) {
    Write-Host ''
    Write-Host '!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!' -ForegroundColor Red
    Write-Host "DESTRUCTIVE changes ($($destructiveItems.Count)) -- DATA WILL BE LOST for these items:" -ForegroundColor Red
    foreach ($item in $destructiveItems) {
      Write-Host "  [$($item.kind)] $($item.description)" -ForegroundColor Red
      if ($item.sqlPreview) { Write-Host "      SQL: $($item.sqlPreview)" -ForegroundColor Yellow }
    }
    Write-Host ''
    Write-Host 'Acknowledgment token (copy exactly; pass to -AcknowledgeDestructive, or submit via' -ForegroundColor Yellow
    Write-Host 'the ControlPanel schema-migration screen on the CURRENTLY RUNNING app):' -ForegroundColor Yellow
    Write-Host "  $($PlanObj.destructiveAckToken)" -ForegroundColor Yellow
    Write-Host '!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!' -ForegroundColor Red
  }
  Write-Host ''
  Write-Host '========================================================' -ForegroundColor Cyan
}

# ---- 1. resolve identity ---------------------------------------------------
$Definition = Join-Path $AppFolder 'definition'
$ConfigSrc  = Join-Path $Definition 'config.json'
$ModelSrc   = Join-Path $Definition 'model.json'
# R10 (EXT-1, "custom-screen mount"): companion web/ assets (hand-written HTML/CSS/JS screens),
# a sibling of definition/ under the app folder -- computed early so it can be passed straight
# through to the generator call below (step 4) instead of copied by hand afterward (the retired
# step 4b). Resolved here, once, so the -WebAssetsRoot passed to both the wrapper path and the
# direct-Java path is always the exact same value.
$WebSrc = Join-Path $AppFolder 'web'
$HasWebAssets = Test-Path -LiteralPath $WebSrc
foreach ($p in @($AppFolder, $ProductRepo, $RuntimeCurrent, $Definition, $ConfigSrc, $ModelSrc)) {
  if (-not (Test-Path -LiteralPath $p)) { throw "Required path not found: $p" }
}
$cfg = Read-JsonFile $ConfigSrc
$AppId          = $cfg.scenario.name
$ServerPort     = if ($cfg.runtime.serverPort) { [int]$cfg.runtime.serverPort } else { 8090 }
# npdev-default-start-profile (REG-392): the app's own database unless it has none. The same rule as OperationalRunbookEmitter.
$DeclaredDb     = Join-Path $Definition 'db.definition.json'
$HasDatabase    = (Test-Path -LiteralPath $DeclaredDb) -and ("$((Read-JsonFile $DeclaredDb).database.engine)" -ne 'InMemory')
$SpringProfiles = if ($cfg.runtime.springProfile) { $cfg.runtime.springProfile } elseif ($HasDatabase) { 'dev,trial' } else { 'dev,step0,trial' }
$ApiKey         = if ($cfg.trialDefaults.apiKey) { $cfg.trialDefaults.apiKey } else { 'dev-key' }
$ConsoleMode    = if ($cfg.console -and $cfg.console.mode) { "$($cfg.console.mode)" } else { 'none' }
$OutRoot        = Join-Path $BuildRoot $AppId

$RuntimeInvoker = Join-Path $RuntimeCurrent 'invoke-npdev-generator.ps1'
if (-not (Test-Path -LiteralPath $RuntimeInvoker)) { throw "Generator runtime not prepared: $RuntimeInvoker" }
# Hosting proof 2026-12-14 (defect c): AppGen\generator-runtime\current is a COPY of the built generator and is
# not refreshed by anything but Rebuild-And-Restage.ps1, so an app can be generated by a generator weeks older
# than the source with no sign of it (the proof's cache was 4 days behind, and the Dockerfile fix it was about
# never showed up). Non-fatal: say so once, name the newest changed file and the one command that fixes it.
try {
  $runtimeManifestPath = Join-Path $RuntimeCurrent 'generator-runtime-manifest.json'
  $generatorSrc = Join-Path $ProductRepo 'NPDevGenerator\generator\src\main'
  if ((Test-Path -LiteralPath $runtimeManifestPath) -and (Test-Path -LiteralPath $generatorSrc)) {
    # ConvertFrom-Json already turns an ISO timestamp into a [datetime]; the cast covers both that and a string.
    $runtimeBuiltAt = ([datetime](Read-JsonFile $runtimeManifestPath).generatedAt).ToUniversalTime()
    $newestSrc = Get-ChildItem -LiteralPath $generatorSrc -Recurse -File -ErrorAction SilentlyContinue |
      Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if ($newestSrc -and $newestSrc.LastWriteTimeUtc -gt $runtimeBuiltAt.AddMinutes(1)) {
      Write-Warning ("The generator that will build this app may be OLDER than the generator source: the runtime in " +
        "$RuntimeCurrent was prepared $($runtimeBuiltAt.ToString('yyyy-MM-dd HH:mm')) UTC, but $($newestSrc.Name) changed " +
        "$($newestSrc.LastWriteTimeUtc.ToString('yyyy-MM-dd HH:mm')) UTC. If the app ignores a generator change, run " +
        "scripts\appgen\Rebuild-And-Restage.ps1 (skill rebuild-app) first.")
    }
  }
} catch { Write-Verbose "generator-runtime freshness check skipped: $($_.Exception.Message)" }
$RuntimeHostTemplate = Join-Path $ProductRepo 'NPDevRuntimeHost'
$ContractSchemas     = Join-Path $ProductRepo 'NPDevContract\schemas'
foreach ($p in @($RuntimeHostTemplate, $ContractSchemas)) {
  if (-not (Test-Path -LiteralPath $p)) { throw "Required product-repo path not found: $p" }
}

Write-Step "App id   : $AppId"
Write-Step "Out root : $OutRoot"
Write-Step "Port     : $ServerPort  Profiles: $SpringProfiles"

# ---- 1a. LNCH-1 P6 (task 6.2c): capture the previous compiled model BEFORE the wipe ----------
# -Upgrade (and -PlanOnly, so its preview reflects a real diff rather than always reading as a
# fresh install) need the PREVIOUS FinalApp output's canonical compiled-model.json to compute a
# real migration plan against -- but step 2 immediately below deletes the entire $OutRoot
# (including this file, at $OutRoot\App\npdev-generated\src\main\resources\npdev\compiled-model.json)
# before the generator ever runs again. This is the one narrow window where both the OLD file and
# the about-to-be-regenerated NEW one can coexist (the wipe happens BEFORE the generator call, not
# after) -- read/copy it out to a location OUTSIDE $OutRoot right now, before it is destroyed.
# LNCH-1 closeout C4 (finding C-B2 / LNCH-1-B8). The capture above was only ever written to a
# GUID-named file under %TEMP% that nothing ever read again, so it did not survive a FAILED run in
# any USABLE sense: if generation failed after the wipe below, $OutRoot no longer held a compiled
# model, and the NEXT -PlanOnly silently reported "Fresh install -- no previous compiled model to
# diff against" and exited 0 -- the script-friendly "safe to proceed" signal -- for a database that
# actually needed a destructive change. A wrong plan presented as a valid one.
#
# So the snapshot is now ALSO written to a durable, DISCOVERABLE location under the build-output
# area, next to the plan echoes that already survive rebuilds, under a STABLE filename that the
# next run looks for.
#
# Keyed by the definition folder, NOT by $AppId: several shipped definitions deliberately share one
# scenario.name and therefore one $OutRoot (verified 2026-07-20: simple-user-registry-h2local,
# -postgres and -h2local-freshdb are all scenario.name "simple-user-registry"). Keying the snapshot
# by $AppId alone would let one app's model be diffed against another's and presented as
# authoritative -- worse than the bug being fixed here.
$AppDefinitionKey = (Split-Path -Leaf $AppFolder) -replace '[^A-Za-z0-9_.-]', '_'
$PlanArtifactDir = Join-Path (Split-Path -Parent $BuildRoot) "$AppId\migration-plans"
$PreservedCompiledModelPath = Join-Path $PlanArtifactDir "previous-compiled-model-$AppDefinitionKey.json"

$PreviousCompiledModelPath = $null
$HasPriorDeploymentEvidence = $false
if ($PlanOnly -or $Upgrade) {
  $PriorCompiledModelPath = Join-Path $OutRoot 'App\npdev-generated\src\main\resources\npdev\compiled-model.json'
  if (Test-Path -LiteralPath $PriorCompiledModelPath) {
    $PlanScratchDir = Join-Path ([System.IO.Path]::GetTempPath()) 'npdev-build-npdevapp-scratch'
    New-Item -ItemType Directory -Force -Path $PlanScratchDir | Out-Null
    $PreviousCompiledModelPath = Join-Path $PlanScratchDir "$AppId-previous-compiled-model-$([Guid]::NewGuid().ToString('N')).json"
    Copy-Item -LiteralPath $PriorCompiledModelPath -Destination $PreviousCompiledModelPath -Force
    Write-Step "Captured previous compiled model before wipe: $PreviousCompiledModelPath"

    # Durable copy (C4), so a failed run below cannot leave the next plan blind.
    New-Item -ItemType Directory -Force -Path $PlanArtifactDir | Out-Null
    Copy-Item -LiteralPath $PriorCompiledModelPath -Destination $PreservedCompiledModelPath -Force
    Write-Step "Preserved previous compiled model outside the wiped tree: $PreservedCompiledModelPath"
  }
  elseif (Test-Path -LiteralPath $PreservedCompiledModelPath) {
    # $OutRoot's copy is gone but a previous run preserved one -- the failed-upgrade case. Diff
    # against the preserved snapshot, which is still the model this app was last GENERATED from.
    $PreviousCompiledModelPath = $PreservedCompiledModelPath
    Write-Step "No compiled model in the output root (a previous run was wiped or failed) -- using the preserved snapshot: $PreservedCompiledModelPath"
  }
  else {
    # Neither. Is there durable EVIDENCE this app was ever generated before? The plan echoes written
    # by past -Upgrade runs are exactly that, and they survive every wipe. If any exist, this is NOT
    # a fresh install and we must NOT pretend otherwise -- refuse instead of degrading.
    $PriorPlanEchoes = @(Get-ChildItem -LiteralPath $PlanArtifactDir -Filter 'plan-*.json' -ErrorAction SilentlyContinue)
    $HasPriorDeploymentEvidence = ($PriorPlanEchoes.Count -gt 0)
    if ($HasPriorDeploymentEvidence) {
      throw @"
Refusing to emit a migration plan for '$AppId' ($AppDefinitionKey).

This app has evidence of a PRIOR deployment -- $($PriorPlanEchoes.Count) migration plan artifact(s) in
  $PlanArtifactDir
-- but no previous compiled model is available to diff against:
  missing from the output root : $PriorCompiledModelPath
  missing preserved snapshot   : $PreservedCompiledModelPath

That combination means a previous compiled model existed and was then LOST -- almost always a
generation run that failed AFTER the output root was wiped (LNCH-1-B8). Emitting a plan now would
report 'Fresh install -- no previous compiled model to diff against' and exit 0, which is the
script-friendly 'safe to proceed' signal -- for a database that may well need a destructive change.
That is a wrong plan presented as a valid one, so this refuses instead.

To proceed, restore a real starting point -- rebuild this app successfully once with NEITHER -Upgrade
NOR -PlanOnly (a plain build), which regenerates the compiled model and re-preserves the snapshot.
Note that -Upgrade alone is NOT enough: this guard runs for -Upgrade and -PlanOnly alike, so an
-Upgrade run refuses here too and cannot be the way out. If you genuinely intend a fresh install,
delete the stale plan artifacts in the directory above; that is a deliberate act, which is the point.
"@
    }
    Write-Step "No previous compiled model found at $PriorCompiledModelPath and no prior deployment evidence -- plan will be a fresh-install plan."
  }
}
$PlanJsonPath = Join-Path $OutRoot 'migration-plan.json'

# ---- 2. stage definition ---------------------------------------------------
# PORT-1 made the app's database app-relative (<OutRoot>\App\data) so that a generated app can be
# handed to someone else and still find it. That put the database INSIDE the directory this line used
# to delete wholesale -- so a plain regeneration would have destroyed it, and with it every path
# through SchemaLifecycleExecutor that only runs against an EXISTING database with a changed model
# (KeepExistingIfCompatible, the migration plans, LNCH-1's whole diff machinery). Losing those
# quietly would have been the worse half of this change: the schema-evolution tests would still pass,
# against a fresh database, proving nothing.
#
# So the wipe now spares exactly one directory, in place -- never moved to a temp location and moved
# back, because a generation that fails in between would strand a user's data somewhere they would
# never think to look.
#
# MONITOR_PLAN D10 adds `logs` to the same list, for the same reason one step removed: `logs\`
# holds the app's own stdout from previous runs, and the single most valuable moment to read it is
# right after a regeneration that was itself triggered by something going wrong. Wiping the evidence
# of why the last run failed, as part of the attempt to fix it, is the worst possible timing.
#
# `secrets` joins them for the agent-proxy feature: <App>\secrets\agent-proxy.env holds the operator's
# provider API key, which the generator cannot reproduce and which nothing else on the machine has a
# copy of -- losing it on a regeneration is the same class of loss as `data`. Only the .env.example is
# ever emitted; the real file is written by hand and never overwritten.
# Twin-pair `app-secrets-dir-spared-three-seams` (token: npdev-app-secrets-spared). The Java twin is
# FinalAppAssembler.PRESERVED_APP_DIRECTORIES, which runs in the SAME build and spares its own list --
# a directory added here and not there is deleted anyway, which is exactly how `logs` behaved until now.
# The third seam is Build-ClaudeApp.ps1, which has its own copy of this wipe.
# `backups` (database dumps) and the two .env files (settings the person wrote) cannot be generated again either.
$SparedInsideApp = @('data', 'logs', 'secrets', 'backups', '.env', '.env.app')
$PreservedRoots = @($SparedInsideApp | ForEach-Object { Join-Path $OutRoot "App\$_" })
# An earlier version left the Super User key in the app root or in _ops\, both wiped below: moved into secrets\ first
# (FinalAppAssembler does the same for a generation that does not come through this script).
$KeptSuperUserKey = Join-Path $OutRoot 'App\secrets\SUPER_USER_KEY.txt'
foreach ($earlierKey in @('App\SUPER_USER_KEY.txt', 'App\_ops\SUPER_USER_KEY.txt')) {
  $earlierKeyPath = Join-Path $OutRoot $earlierKey
  if ((Test-Path -LiteralPath $earlierKeyPath) -and -not (Test-Path -LiteralPath $KeptSuperUserKey)) {
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $KeptSuperUserKey) | Out-Null
    Move-Item -LiteralPath $earlierKeyPath -Destination $KeptSuperUserKey
  }
}
if (Test-Path -LiteralPath $OutRoot) {
  if ($PreservedRoots | Where-Object { Test-Path -LiteralPath $_ }) {
    Write-Step ("Removing existing output root (preserving " + (($SparedInsideApp | ForEach-Object { "App\$_" }) -join ', ') + "): $OutRoot")
    Get-ChildItem -LiteralPath $OutRoot -Force | Where-Object { $_.Name -ne 'App' } |
      ForEach-Object { Remove-Item -LiteralPath $_.FullName -Recurse -Force }
    Get-ChildItem -LiteralPath (Join-Path $OutRoot 'App') -Force | Where-Object { $SparedInsideApp -notcontains $_.Name } |
      ForEach-Object { Remove-Item -LiteralPath $_.FullName -Recurse -Force }
  }
  else {
    Write-Step "Removing existing output root: $OutRoot"
    Remove-Item -LiteralPath $OutRoot -Recurse -Force
  }
}
New-Item -ItemType Directory -Force -Path $OutRoot | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $OutRoot '_logs') | Out-Null
$StagedInput = Join-Path $OutRoot 'Input'
New-Item -ItemType Directory -Force -Path $StagedInput | Out-Null
Get-ChildItem -LiteralPath $Definition -Force | ForEach-Object {
  Copy-Item -LiteralPath $_.FullName -Destination $StagedInput -Recurse -Force
}
$ConfigPath       = Join-Path $StagedInput 'config.json'
$ModelPath        = Join-Path $StagedInput 'model.json'
$DbDefinitionPath = Join-Path $StagedInput 'db.definition.json'
if (-not (Test-Path -LiteralPath $DbDefinitionPath)) { throw "db.definition.json not found in staged input: $DbDefinitionPath" }

# ---- 3. patch staged config/model -----------------------------------------
Write-Step 'Patching staged config/model paths.'
$Config = Read-JsonFile $ConfigPath
$Model  = Read-JsonFile $ModelPath
$ArtifactRoot = Join-Path $OutRoot 'ArtifactNP'
$FinalAppRoot = Join-Path $OutRoot 'App'
Set-JsonProp $Config '$schema' (Join-Path $ContractSchemas 'config.schema.json')
Set-JsonProp $Config.scenario 'outputRoot' $OutRoot
Set-JsonProp $Config.bootstrap 'root' $RuntimeHostTemplate
Set-JsonProp $Config.artifact 'root' $ArtifactRoot
Set-JsonProp $Config.finalExec 'root' $FinalAppRoot
if ($Config.trialDefaults) {
  Set-JsonProp $Config.trialDefaults 'pluginDiscoveryMode' 'filesystem-folder'
  Set-JsonProp $Config.trialDefaults 'pluginPackageDirectory' (Join-Path $ArtifactRoot 'npdev-generated\src\main\resources\npdev\plugin-packages')
}
Set-JsonProp $Model '$schema' (Join-Path $ContractSchemas 'model.schema.json')
# Pack $ref paths are left as-authored (relative). ModelSourceResolver requires pack refs to
# stay relative and resolves them against the staged model.json's own directory -- which already
# contains a full copy of the source definition folder (step 2 above copies every top-level item,
# packs/ included), so a pack authored under definition/packs/... resolves correctly without any
# rewriting. Rewriting to an absolute path here (as a previous version of this script did) actively
# breaks generation: ModelSourceResolver.resolveJsonRefUnderRoot explicitly rejects any pack $ref
# that is rooted/absolute ("Pack $ref must be relative, not a drive path"), so an app whose pack is
# colocated under its own definition/ folder (the supported, working pattern) would fail to build.
# 'console' is an AppGen-only field; the generator's config schema is additionalProperties:false,
# so strip it from the staged config before generation (we already captured $ConsoleMode).
if ($Config.PSObject.Properties.Name -contains 'console') { $Config.PSObject.Properties.Remove('console') }
Write-JsonFile $Config $ConfigPath
Write-JsonFile $Model  $ModelPath

# ---- 4. call generator -----------------------------------------------------
# LNCH-1 P6 (task 6.2c): -PlanOnly/-Upgrade/-AcknowledgeDestructive need generator CLI flags
# (--previousCompiledModel/--schemaMigrationPlanOut/--destructiveAcknowledgment, LNCH-1 P6 tasks
# 6.1/6.2b) that invoke-npdev-generator.ps1 -- an AppGen-runtime wrapper script staged OUTSIDE
# this repo at $RuntimeCurrent, with no pass-through mechanism for extra generator arguments --
# does not support (verified by reading its source before writing this). Every PLAIN call (none of
# these three switches/parameter used) keeps calling that wrapper completely unchanged -- zero
# behavior change. Only this opt-in path calls the SAME generator runtime jars directly instead,
# mirroring the wrapper's own classpath resolution and argument shape exactly (config/model/out/
# dbDefinitionPath/runtimeHostTemplate/finalAppOut, --clean, --assembleFinalApp, --cleanFinalApp --
# the wrapper always adds the latter two since Build-NpdevApp.ps1 never passes -NoAssembleFinalApp/
# -NoCleanFinalApp), plus the new flags.
$UsesDirectGeneratorFlags = [bool]$PlanOnly -or [bool]$Upgrade -or (-not [string]::IsNullOrWhiteSpace($AcknowledgeDestructive))
Write-NpdevRunAppProgress -AppRoot $FinalAppRoot -Phase 'GENERATE'
if (-not $UsesDirectGeneratorFlags) {
  Write-Step 'Calling prepared NPDev generator runtime (direct Java; no Gradle).'
  if ($HasWebAssets) {
    & $RuntimeInvoker -ConfigPath $ConfigPath -ModelPath $ModelPath -OutRoot $OutRoot -DbDefinitionPath $DbDefinitionPath -RuntimeHostTemplate $RuntimeHostTemplate -Clean -WebAssetsRoot $WebSrc
  } else {
    & $RuntimeInvoker -ConfigPath $ConfigPath -ModelPath $ModelPath -OutRoot $OutRoot -DbDefinitionPath $DbDefinitionPath -RuntimeHostTemplate $RuntimeHostTemplate -Clean
  }
  $GeneratorExit = $LASTEXITCODE
} else {
  Write-Step 'Calling NPDevGenerator directly (Java) -- migration-plan/acknowledgment flags need pass-through invoke-npdev-generator.ps1 does not provide.'
  $GenRuntimeLibDir = Join-Path $RuntimeCurrent 'lib'
  $GenJars = @(Get-ChildItem -LiteralPath $GenRuntimeLibDir -File -Filter '*.jar' -Force | Sort-Object Name)
  if ($GenJars.Count -eq 0) { throw "No jars found in generator runtime lib folder: $GenRuntimeLibDir" }
  $GenClasspath = ($GenJars | ForEach-Object { $_.FullName }) -join [System.IO.Path]::PathSeparator
  $DirectGeneratorArgs = @(
    '--config', $ConfigPath,
    '--model', $ModelPath,
    '--out', $ArtifactRoot,
    '--dbDefinitionPath', $DbDefinitionPath,
    '--runtimeHostTemplate', $RuntimeHostTemplate,
    '--finalAppOut', $FinalAppRoot,
    '--clean',
    '--assembleFinalApp',
    '--cleanFinalApp'
  )
  if ($PreviousCompiledModelPath) { $DirectGeneratorArgs += @('--previousCompiledModel', $PreviousCompiledModelPath) }
  if ($PlanOnly -or $Upgrade) {
    $DirectGeneratorArgs += @('--schemaMigrationPlanOut', $PlanJsonPath)
    # LNCH-1 closeout C4: belt-and-braces. The step-1a block above already refuses this combination
    # before we get here, so this should be unreachable -- but asserting it at the generator boundary
    # too means any OTHER caller that loses its previous model gets the same refusal instead of a
    # silent fresh-install plan, and it fails loudly if step 1a is ever refactored wrong.
    if (-not $PreviousCompiledModelPath -and $HasPriorDeploymentEvidence) {
      $DirectGeneratorArgs += '--requirePreviousCompiledModel'
    }
  }
  if (-not [string]::IsNullOrWhiteSpace($AcknowledgeDestructive)) { $DirectGeneratorArgs += @('--destructiveAcknowledgment', $AcknowledgeDestructive) }
  if ($HasWebAssets) { $DirectGeneratorArgs += @('--webAssetsRoot', $WebSrc) }
  $DirectJavaArgs = @('-cp', $GenClasspath, 'com.npdev.generator.GeneratorMain') + $DirectGeneratorArgs

  # Mirror invoke-npdev-generator.ps1's own report+log writing (report.status/exitCode consumed
  # later at step 4a2/the build-app-report.json section; the failure message just below points here
  # regardless of which branch ran) -- without this, a -PlanOnly/-Upgrade/-AcknowledgeDestructive
  # failure would point at a log file the direct-invocation path never created.
  $GenLogDir = Join-Path $OutRoot '_logs'
  New-Item -ItemType Directory -Force -Path $GenLogDir | Out-Null
  $GenLogPath = Join-Path $GenLogDir 'generator-direct-java.log'
  $GenReportPath = Join-Path $OutRoot 'generator-direct-java-report.json'
  $GenStartedAt = Get-Date
  Push-Location $RuntimeCurrent
  try {
    $GenOutput = & java @DirectJavaArgs 2>&1
    $GeneratorExit = $LASTEXITCODE
    $GenOutput | ForEach-Object { Write-Host $_ }
  } finally {
    Pop-Location
  }
  $GenFinishedAt = Get-Date
  @(
    'NPDevGenerator direct Java invocation (Build-NpdevApp.ps1 -PlanOnly/-Upgrade/-AcknowledgeDestructive path)',
    "StartedAt: $($GenStartedAt.ToString('o'))",
    "FinishedAt: $($GenFinishedAt.ToString('o'))",
    "ExitCode: $GeneratorExit",
    '',
    'Command:',
    'java ' + (($DirectJavaArgs | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }) -join ' '),
    '',
    'Output:',
    ($GenOutput -join [Environment]::NewLine)
  ) | Set-Content -LiteralPath $GenLogPath -Encoding UTF8
  Write-JsonFile ([ordered]@{
    schemaVersion = 'npdev-generator-direct-java-report.v1'
    startedAt = $GenStartedAt.ToString('o'); finishedAt = $GenFinishedAt.ToString('o')
    exitCode = $GeneratorExit; status = if ($GeneratorExit -eq 0) { 'passed' } else { 'failed' }
    runtimeRoot = $RuntimeCurrent; mainClass = 'com.npdev.generator.GeneratorMain'
    configPath = $ConfigPath; modelPath = $ModelPath; outRoot = $OutRoot
    artifactOut = $ArtifactRoot; finalAppOut = $FinalAppRoot
    runtimeHostTemplate = $RuntimeHostTemplate; dbDefinitionPath = $DbDefinitionPath; logPath = $GenLogPath
  }) $GenReportPath
}
if ($GeneratorExit -ne 0) {
  Write-Host "Generator FAILED ($GeneratorExit). See $OutRoot\_logs\generator-direct-java.log" -ForegroundColor Red
  exit $GeneratorExit
}
Write-Step 'Generator succeeded.'

# ---- 4a2. LNCH-1 P6 (task 6.2c): print + (for -Upgrade) durably echo the migration plan --------
if ($PlanOnly -or $Upgrade) {
  if (-not (Test-Path -LiteralPath $PlanJsonPath)) {
    throw "Expected a migration plan at $PlanJsonPath but it was not written by the generator."
  }
  $PlanObj = Read-JsonFile $PlanJsonPath
  $HasDestructive = @($PlanObj.items | Where-Object { $_.destructive }).Count -gt 0

  if ($Upgrade) {
    # Echoed OUTSIDE the wiped tree, sibling to $BuildRoot (not nested inside it), per the plan's
    # explicit ask -- so this plan survives the NEXT build's wipe too, as an operator-facing trail.
    # $PlanArtifactDir is the same directory C4's preserved compiled-model snapshot lives in, and
    # these echoes are what C4 reads as "evidence of a prior deployment" -- computed once, above.
    New-Item -ItemType Directory -Force -Path $PlanArtifactDir | Out-Null
    $SafeFingerprint = ("$($PlanObj.toFingerprint)" -replace '[^A-Za-z0-9_.-]', '_')
    $PlanEchoPath = Join-Path $PlanArtifactDir "plan-$SafeFingerprint.json"
    Copy-Item -LiteralPath $PlanJsonPath -Destination $PlanEchoPath -Force
    Write-Step "Migration plan echoed outside the wiped tree: $PlanEchoPath"
  }

  Write-MigrationPlanTable -PlanObj $PlanObj

  if ($PlanOnly) {
    Write-Host ''
    if ($HasDestructive) {
      Write-Host '-PlanOnly: destructive item(s) present -- exiting 1 (script-friendly gate signal).' -ForegroundColor Yellow
      exit 1
    }
    Write-Host '-PlanOnly: no destructive items -- exiting 0.' -ForegroundColor Green
    exit 0
  }
}

# ---- 4b. (RETIRED) mount companion web/ assets into the app static folder --------------------
# R10 (EXT-1, "custom-screen mount"): this used to Copy-Item $WebSrc's contents into the app's
# static folder by hand, in PowerShell -- the ONE PowerShell copy the roadmap card named, now
# retired. The generator itself mounts them (FinalAppAssembler.mountWebAssets, reached via
# --webAssetsRoot, passed above in step 4 whenever $HasWebAssets is true) so Build-ClaudeApp.ps1
# and `npdev generate app` get the identical mount instead of each maintaining their own copy.
$GeneratedAppRoot = Join-Path $OutRoot 'App'

# ---- 4c. companion pages + menu tree ----
# definition\pages.json / definition\menu.json (siblings of model.json) are turned into
# npdev-seed/workspace-menu-pages-seed.json by the GENERATOR now (CompanionPagesMenuEmitter,
# 2026-10-07), so every builder -- AppGen, NPDevSamples, npdev generate -- gets the same menu
# entries. Nothing to do here.

# ---- 4d. copy definition/seeds/*.json (smart/raw mock-data seeds) into npdev-seed/data-seeds/ ----
# definition/seeds/<id>.json is an AppGen-authoring-only convention (like pages.json/menu.json
# above) -- never forwarded to the generator. Copied verbatim (no flattening, unlike menu.json)
# into a classpath folder SeedDataService (NPDevRuntimeHost) reads at runtime via
# DataSeedAdminController (GET /api/admin/seeds, POST /api/admin/seeds/{id}/run). A generated
# index.json manifest lists id/label/description/kind for each file so the runtime doesn't need
# to scan the classpath inside a packaged jar.
$SeedsSrcDir = Join-Path $Definition 'seeds'
if (Test-Path -LiteralPath $SeedsSrcDir) {
  $SeedsDstDir = Join-Path $GeneratedAppRoot 'src\main\resources\npdev-seed\data-seeds'
  New-Item -ItemType Directory -Force -Path $SeedsDstDir | Out-Null
  Write-Step "Copying declared data seeds from $SeedsSrcDir."
  $seedManifest = @()
  Get-ChildItem -LiteralPath $SeedsSrcDir -Filter '*.json' -File | ForEach-Object {
    $seedJson = Read-JsonFile $_.FullName
    if (-not $seedJson.id) { throw "Seed file $($_.FullName) is missing required 'id'." }
    if ($seedJson.id -ne [System.IO.Path]::GetFileNameWithoutExtension($_.Name)) {
      throw "Seed file $($_.FullName): 'id' ($($seedJson.id)) must match the filename stem."
    }
    Copy-Item -LiteralPath $_.FullName -Destination $SeedsDstDir -Force
    $seedManifest += [ordered]@{
      id          = $seedJson.id
      label       = $seedJson.label
      description = $seedJson.description
      kind        = if ($seedJson.kind) { $seedJson.kind } else { 'smart' }
    }
  }
  # -AsArray (REG-189): a one-seed app would otherwise serialize this manifest as a bare object;
  # SeedDataService.listAvailable() now tolerates that shape too, but the writer should be correct.
  Write-JsonFile $seedManifest (Join-Path $SeedsDstDir 'index.json') -AsArray
  Write-Step "data-seeds/index.json written with $($seedManifest.Count) seed(s)."
}

# ---- 4e. copy definition/exploration-config.json into the app's _ops toolbox --------------
# MON-19: npdev_explore reads <app>/_ops/exploration-config.json, but nothing wrote it -- every
# narrow excuse had to be hand-placed after each rebuild, which wipes _ops wholesale. Source it from
# the app definition (definition/exploration-config.json), exactly like the seeds above, and copy it
# into the generated app's _ops so it is re-established on every build instead of surviving only until
# the next regeneration.
$ExplorationConfigSrc = Join-Path $Definition 'exploration-config.json'
if (Test-Path -LiteralPath $ExplorationConfigSrc) {
  $ExplorationConfigDst = Join-Path $GeneratedAppRoot '_ops\exploration-config.json'
  New-Item -ItemType Directory -Force -Path (Split-Path -Parent $ExplorationConfigDst) | Out-Null
  Copy-Item -LiteralPath $ExplorationConfigSrc -Destination $ExplorationConfigDst -Force
  Write-Step "Copied definition/exploration-config.json into the app's _ops toolbox."
}

# ---- 5. resolve RuntimeHost libs ------------------------------------------
$GeneratedAppRoot = Join-Path $OutRoot 'App'
$LibsResult = [ordered]@{ status = 'skipped'; libsDir = $RuntimeHostLibsDir }
if ($GenerateOnly -or $SkipRuntimeHostLibs) {
  Write-Step 'Skipping RuntimeHost libs resolution.'
}
else {
  $libsManifest = Join-Path $RuntimeHostLibsDir 'runtimehost-libs-manifest.json'
  if (-not (Test-Path -LiteralPath $libsManifest)) {
    throw "RuntimeHost libs manifest not found: $libsManifest. Stage with scripts\runtimehost\sync-runtimehost-libs.ps1 -BuildLocalJars."
  }
  $m = Read-JsonFile $libsManifest
  $required = @($m.requiredStagedJars)
  $missing = @($required | Where-Object { -not (Test-Path -LiteralPath (Join-Path $RuntimeHostLibsDir $_)) })
  if ($missing.Count -gt 0) { throw "RuntimeHost libs incomplete. Missing: $($missing -join ', ')" }
  $LibsResult = [ordered]@{ status = 'resolved'; libsDir = $RuntimeHostLibsDir; jarCount = (@(Get-ChildItem -LiteralPath $RuntimeHostLibsDir -Filter *.jar).Count) }
  Write-Step "RuntimeHost libs resolved ($($LibsResult.jarCount) jars)."
}

# ---- 6. emit _ops toolbox --------------------------------------------------
# OPS-2: ONE real toolbox -- App\_ops, the same folder the Java OperationalRunbookEmitter writes
# into. The wrapper folder $LegacyOpsDir (a sibling of App) only forwards old script names to it.
$OpsDir = Join-Path $GeneratedAppRoot '_ops'
$LegacyOpsDir = Join-Path $OutRoot '_ops'
New-Item -ItemType Directory -Force -Path $OpsDir | Out-Null
# How this app signs people in, as generation resolved it: a jwt app has accounts, so the scripts below sign in and
# make no API key. A generator-runtime older than that field leaves config.json's own value.
$EmittedPlanPath = Join-Path $OpsDir 'resolved-db-plan.json'
$AuthMode = if (Test-Path -LiteralPath $EmittedPlanPath) { "$((Read-JsonFile $EmittedPlanPath).authMode)" } else { '' }
if (-not $AuthMode) { $AuthMode = "$($cfg.defaults.'auth.mode')".Trim().ToLowerInvariant() }
$Plan = [ordered]@{
  appId = $AppId; appName = $AppId; outRoot = $OutRoot; appRoot = $GeneratedAppRoot
  authMode = $AuthMode
  serverPort = $ServerPort; apiKey = $ApiKey; springProfiles = $SpringProfiles
  baseUrl = "http://localhost:$ServerPort"; runtimeHostLibsDir = $RuntimeHostLibsDir
  # R-G1 (docs/REMEDIATION_PLAN.md): Check-Provenance.ps1 needs the app's SOURCE web/ directory
  # (where *.panel.json manifests are authored, in AppGen/apps/<App>/web) -- distinct from
  # $GeneratedAppRoot's copy under src/main/resources/static, which is a build artifact, not the
  # source of truth an author edits. Blank when the app has no web/ directory at all.
  webSourceDir = $(if (Test-Path -LiteralPath $WebSrc) { $WebSrc } else { '' })
  productRepo = $ProductRepo
}
Write-JsonFile $Plan (Join-Path $OpsDir 'app-plan.json')

# ---- resolved DB plan + environment lifecycle (H2Server / InMemory) --------
$DbDef = Read-JsonFile $DbDefinitionPath
$Engine = "$($DbDef.database.engine)"
$JdbcUrl = "$($DbDef.database.jdbcUrl)"
$H2Port = 9092
# PORT-1. Was `Join-Path 'D:\WorkSpace\NPDev\Build\databases' $AppId` -- this machine's drive letter,
# written as a default in a script that ships to everyone, which is REG-144's family in a place its
# eleven-site sweep did not reach. It is now the SAME anchor the generator uses (<FinalApp>/data), so
# this toolbox and the app it operates cannot name two different databases -- the QUAL-3 defect.
#
# The old jdbcUrl-derived override is deleted rather than adapted: it existed to recover the absolute
# root from an H2Server URL, and the URL is app-relative now, so `Split-Path -Parent` on it would
# produce a relative fragment that resolves against whatever directory the caller happened to be in.
$DataRoot = Join-Path $GeneratedAppRoot 'data'
if ($JdbcUrl -match 'tcp://localhost:(\d+)/') { $H2Port = [int]$Matches[1] }
$DbPlan = [ordered]@{
  engine = $Engine; appId = $AppId; serverPort = $ServerPort; apiKey = $ApiKey
  hostPort = $H2Port; resolvedDataRoot = $DataRoot; jdbcUrl = $JdbcUrl
  resolvedDatabaseName = "$($DbDef.database.databaseName)"
  # The H2Server baseDir. NOT the data root: the app's URL carries './data/<db>', which H2 resolves
  # SERVER-side, so a server anchored at <App>/data would open <App>/data/data/<db> -- a second,
  # silently-created, empty database.
  appRoot = $GeneratedAppRoot
  runtimeHostLibsDir = $RuntimeHostLibsDir
}
# S17b Secrets Manager consumer wiring: prefer the OS keyring over db.definition.json's own
# plaintext `database.password`. This is additive, not a migration -- when no keyring entry
# exists (the common case for a local H2 app, which has no password to speak of), the plaintext
# field is used exactly as before. resolved-db-plan.json itself still carries the RESOLVED value
# in plaintext either way: DBeaver-connection-info printing, the {password} profile-substitution
# used by backup/restore exec commands, and the POSIX/PowerShell launchers all read it from this
# file today, so removing the plaintext field here would break those, not secure them. What
# changes is the SOURCE the human enters it into -- the keyring, via the Manager's Secrets tab or
# `npdev-manager --set-secret-env db <env> <id>`, instead of typing it into db.definition.json.
$Password = "$($DbDef.database.password)"
$NpdevManagerExe = if ($env:NPDEV_MANAGER_EXE) { $env:NPDEV_MANAGER_EXE }
                    else { (Get-Command npdev-manager.exe -ErrorAction SilentlyContinue).Source }
if ($NpdevManagerExe) {
  $KeyringPassword = & $NpdevManagerExe '--get-secret-env' 'db' $SecretEnv $AppId 2>$null
  if ($LASTEXITCODE -eq 0 -and $KeyringPassword) { $Password = $KeyringPassword }
}
# MON-9 / OPS-2. THIS FILE HAS TWO WRITERS and this one runs last.
#
# `OperationalRunbookEmitter.toPlanJson()` (Java) builds the rich plan (storageMode, physicalDatabase,
# schemaFingerprint, profile, dbeaver, smoke, schemaLifecycle, password, ...) and writes it to
# App\_ops\resolved-db-plan.json during generation -- the SAME folder $OpsDir now names. This script
# must therefore MERGE into it (only the keyring-resolved password), never overwrite it with the
# 10-key map above: that overwrite is what made an AppGen app's plan lose physicalDatabase/profile.
# The map above is kept only as the fallback when the Java emitter did not write a plan at all.
$JavaPlanPath = Join-Path $OpsDir 'resolved-db-plan.json'
if (Test-Path -LiteralPath $JavaPlanPath) {
  $JavaPlan = Read-JsonFile $JavaPlanPath
  if ($Password) { $JavaPlan | Add-Member -NotePropertyName password -NotePropertyValue $Password -Force }
  Write-JsonFile $JavaPlan $JavaPlanPath
}
else {
  Write-Host "WARNING: no Java-emitted resolved-db-plan.json at $JavaPlanPath; writing the minimal AppGen plan." -ForegroundColor Yellow
  if ($Password) { $DbPlan['password'] = $Password }
  Write-JsonFile $DbPlan $JavaPlanPath
}

# OPS-2: Start-Environment.ps1 / Stop-Environment.ps1 are the Java-emitted ones already in App\_ops;
# writing them here would overwrite them.

$BuildApp = @'
param([switch]$Force)
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json

# Pre-flight: a running instance locks build\libs\FinalExec-*.jar and would make
# gradle ':clean' fail. Detect it (listener on the app port and/or app.pid), warn,
# and let the operator choose to stop it or cancel. Use -Force to stop without asking.
$running = @()
# XPLAT-2a: Get-NetTCPConnection is Windows-only; lsof / ss elsewhere.
function Get-ListenerPids([int]$Port) {
  if (Get-Command Get-NetTCPConnection -ErrorAction SilentlyContinue) {
    return @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess)
  }
  $found = @()
  if (Get-Command lsof -CommandType Application -ErrorAction SilentlyContinue) {
    $found = @(& lsof -nP "-iTCP:$Port" -sTCP:LISTEN -t 2>$null | Where-Object { "$_".Trim() -match '^\d+$' } | ForEach-Object { [int]"$_".Trim() })
  }
  if ($found.Count -eq 0 -and (Get-Command ss -CommandType Application -ErrorAction SilentlyContinue)) {
    $found = @(& ss -H -ltnp "sport = :$Port" 2>$null | ForEach-Object { [regex]::Matches("$_", 'pid=(\d+)') } | ForEach-Object { [int]$_.Groups[1].Value })
  }
  return @($found)
}
$running += @(Get-ListenerPids $plan.serverPort)
$pidFile = Join-Path $PSScriptRoot 'app.pid'
if (Test-Path -LiteralPath $pidFile) {
  $fp = 0; [void][int]::TryParse((Get-Content -Raw -LiteralPath $pidFile).Trim(), [ref]$fp)
  if ($fp -and (Get-Process -Id $fp -ErrorAction SilentlyContinue)) { $running += $fp }
}
$running = @($running | Sort-Object -Unique)
if ($running.Count -gt 0) {
  Write-Host ""
  Write-Host "WARNING: $($plan.appName) appears to be RUNNING (PID $($running -join ', '), port $($plan.serverPort))." -ForegroundColor Yellow
  Write-Host "A build now would fail at ':clean' because the running app locks FinalExec-*.jar." -ForegroundColor Yellow
  $stopIt = $false
  if ($Force) { $stopIt = $true; Write-Host "-Force: stopping the running app." }
  elseif ([Environment]::UserInteractive) {
    $ans = Read-Host "Stop the running app and continue the build? [y/N]"
    $stopIt = ($ans -match '^(y|yes)$')
  } else {
    Write-Host "Non-interactive shell: re-run with -Force to stop it automatically. Cancelling." -ForegroundColor Red
    exit 2
  }
  if (-not $stopIt) { Write-Host "Build cancelled - the app is still running." -ForegroundColor Yellow; exit 2 }
  $stopApp = Join-Path $PSScriptRoot 'Stop-App.ps1'
  if (Test-Path -LiteralPath $stopApp) { & $stopApp }
  foreach ($procId in $running) { Get-Process -Id $procId -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue }
  Start-Sleep -Seconds 2
}

try {
  $npdevProgress = [ordered]@{ schemaVersion = 'npdev-run-app-progress.v1'; phase = 'BUILD'; updatedAt = (Get-Date).ToUniversalTime().ToString('o'); pid = $PID }
  ($npdevProgress | ConvertTo-Json) | Set-Content -LiteralPath (Join-Path $plan.appRoot 'npdev-run-app-progress.json') -Encoding UTF8
} catch { }
Write-Host "Building $($plan.appName) at $($plan.appRoot)"
# OPS-2: ONE build recipe -- the Java-emitted Build-FinalApp.ps1 in this same folder.
& (Join-Path $PSScriptRoot 'Build-FinalApp.ps1') -SkipTests
exit $LASTEXITCODE
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Build-App.ps1') -Value $BuildApp -Encoding UTF8

# REG-152: this pipeline generates its own, separate _ops toolbox and never called
# OperationalRunbookEmitter's Ensure-NpdevApiKey (R7 Stage C) at all -- an app launched through it
# still booted with application-dev.yml's live, published dev-key/api-dev ADMIN mapping. Same
# algorithm, same secrets\api-key.env file format (NPDEV_AUTH_API_KEYS=<key>=dev:developer:admin)
# as the Java-emitted version in OperationalRunbookEmitter.API_KEY_PROVISIONER, so both pipelines
# idempotently share ONE key per app (app-plan.json's appRoot and OperationalRunbookEmitter's
# finalAppRoot are the same directory -- $OutRoot\App). Kept as its own copy rather than shared
# tooling: every emitted _ops script here is deliberately self-contained (see the
# Get-NPDevGradleWrapperExecutable precedent above), since a generated app's toolbox must not
# depend on dot-sourcing anything from the platform repo.
$ApiKeyProvisioner = @'
function Ensure-NpdevApiKey {
  param([string]$AppRoot)
  $secretsDir = Join-Path $AppRoot 'secrets'
  $keyFile = Join-Path $secretsDir 'api-key.env'
  # REG-157: a PRE-EXISTING keyFile that produces no usable mapping (empty, or no non-comment
  # line contains '=') used to be trusted as-is -- $env:NPDEV_AUTH_API_KEYS stayed unset, and the
  # caller's own header-parsing .Split('=', 2)[0] crashed with an uncaught null-reference a few
  # lines later. Treat "present but unusable" the same as "absent": regenerate.
  $needsGeneration = -not (Test-Path -LiteralPath $keyFile)
  if (-not $needsGeneration) {
    $hasUsableMapping = $false
    foreach ($rawLine in (Get-Content -LiteralPath $keyFile)) {
      $line = $rawLine.Trim()
      if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) { $hasUsableMapping = $true; break }
    }
    $needsGeneration = -not $hasUsableMapping
  }
  if ($needsGeneration) {
    if (-not (Test-Path -LiteralPath $secretsDir)) { New-Item -ItemType Directory -Force -Path $secretsDir | Out-Null }
    $bytes = New-Object byte[] 24
    [System.Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    $key = ([Convert]::ToBase64String($bytes) -replace '[^a-zA-Z0-9]', '')
    Set-Content -LiteralPath $keyFile -Value ('NPDEV_AUTH_API_KEYS=' + $key + '=dev:developer:admin') -Encoding UTF8 -NoNewline
    Write-Host ''
    Write-Host '==========================================================================' -ForegroundColor Yellow
    Write-Host 'Generated a new admin API key for this app (printed once, saved to:' -ForegroundColor Yellow
    Write-Host "  $keyFile" -ForegroundColor Yellow
    Write-Host "X-Api-Key: $key" -ForegroundColor Yellow
    Write-Host '==========================================================================' -ForegroundColor Yellow
    Write-Host ''
  }
  foreach ($rawLine in (Get-Content -LiteralPath $keyFile)) {
    $line = $rawLine.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
      $parts = $line.Split('=', 2)
      $name = $parts[0].Trim()
      if ($name) { Set-Item -Path ("env:" + $name) -Value $parts[1].Trim() }
    }
  }
}

'@

# The twin of Get-NpdevSignInToken in OperationalRunbookEmitter's Smoke-Test.ps1, without its parameters: a password
# given as one would be on a command line.
$SignIn = @'
# This app runs on this machine: never hand a password or key to a proxy (PowerShell 7 sends even localhost to HTTP_PROXY).
if ($PSVersionTable.PSVersion.Major -ge 6) { $PSDefaultParameterValues['Invoke-RestMethod:NoProxy'] = $true }
# A jwt app has accounts, not an API key: sign in once, with NPDEV_APP_USERNAME / NPDEV_APP_PASSWORD or else the first
# administrator's file. Never retries -- the app throttles repeated wrong passwords. The password goes in the request
# body only.
function Get-NpdevSignInToken {
  param([string]$BaseUrl, [string]$AppRoot)
  $username = $env:NPDEV_APP_USERNAME
  $secret = $env:NPDEV_APP_PASSWORD
  $source = 'NPDEV_APP_USERNAME and NPDEV_APP_PASSWORD'
  if (-not $username -or -not $secret) {
    $adminFile = Join-Path (Join-Path $AppRoot 'secrets') 'FIRST_ADMIN.txt'
    if (-not (Test-Path -LiteralPath $adminFile)) {
      throw 'No account to sign in with: set NPDEV_APP_USERNAME and NPDEV_APP_PASSWORD.'
    }
    foreach ($line in (Get-Content -LiteralPath $adminFile -Encoding UTF8)) {
      if ($line.StartsWith('username=')) { $username = $line.Substring(9) }
      elseif ($line.StartsWith('password=')) { $secret = $line.Substring(9) }
    }
    $source = $adminFile
  }
  try {
    $answer = Invoke-RestMethod -Method POST -Uri "$BaseUrl/api/auth/login" -ContentType 'application/json' -Body (@{ username = $username; password = $secret } | ConvertTo-Json) -TimeoutSec 15
  } catch {
    if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq 401) {
      throw "Sign-in refused for the account in $source. If its password was changed, set NPDEV_APP_USERNAME and NPDEV_APP_PASSWORD."
    }
    throw
  }
  if (-not $answer.token) { throw 'That account needs a second sign-in step, which this script cannot do. Use another account.' }
  return $answer.token
}

'@

# OPS-2: Start-App.ps1/Stop-App.ps1 are the Java-emitted guarded scripts that already live in this
# folder (App\_ops). Never write a shim here: it would overwrite them with a script that calls itself.

# SER-P6.4 (Surface 2): sibling of Build-App.ps1/Start-App.ps1 -- same jar-lookup pattern as
# Start-App.ps1, but runs the jar ONCE in the FOREGROUND (not Start-Process/backgrounded) so this
# script can capture the app's own verdict exit code and propagate it. Deliberately does NOT call
# Start-Environment.ps1 -- -ImpactOnly is a pre-deploy check against the TARGET's already-live
# database, not a fresh local boot. npdev.schema.lifecycle.mode=REPORT_ONLY makes
# SchemaLifecycleExecutor compute + print the impact report and System.exit before any DDL/write and
# before the web server binds a port, so nothing long-running is left behind.
$ImpactOnlyApp = @'
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json
$jar = Get-ChildItem -LiteralPath $plan.appRoot -Recurse -Filter 'FinalExec-*.jar' -ErrorAction SilentlyContinue |
       Where-Object { $_.FullName -like '*[\/]build[\/]libs[\/]*' -and $_.Name -notlike '*-plain.jar' } | Select-Object -First 1
if ($null -eq $jar) { Write-Host 'Runnable jar not found. Run Build-App.ps1 first.' -ForegroundColor Red; exit 1 }
Write-Host "Computing schema impact for $($plan.appName) against its configured live database (zero writes)..."
# REG-152 review: deliberately NOT calling Ensure-NpdevApiKey here. REPORT_ONLY mode never sends
# an HTTP request or checks X-Api-Key -- SchemaLifecycleExecutor exits before the web server binds
# a port -- so the key is never consumed, and calling the provisioner would perform an
# unnecessary filesystem write against a script whose own banner promises "zero writes".
# StartupValidator still passes: application-dev.yml's own npdev.auth.api-keys mapping (left
# untouched by design, see application-dev.yml's own comments) is a valid mapping on its own.
$javaArgs = @("-Dnpdev.schema.lifecycle.mode=REPORT_ONLY", '-jar', $jar.FullName,
              "--server.port=$($plan.serverPort)", "--spring.profiles.active=$($plan.springProfiles)")
& java @javaArgs
$code = $LASTEXITCODE
switch ($code) {
  0 { Write-Host "Impact: NO_CHANGES/SAFE (exit 0)." -ForegroundColor Green }
  2 { Write-Host "Impact: NEEDS_ATTENTION (exit 2) -- review the table above." -ForegroundColor Yellow }
  3 { Write-Host "Impact: DESTRUCTIVE (exit 3) -- review the table above; an acknowledgment token is required to deploy." -ForegroundColor Red }
  default { Write-Host "Impact check did not complete cleanly (exit $code) -- see output above." -ForegroundColor Red }
}
exit $code
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Impact-Only.ps1') -Value $ImpactOnlyApp -Encoding UTF8

# 3.2 (B4 migrate-only + progress-aware waiting): sibling of Impact-Only.ps1, same jar-lookup /
# foreground-run / exit-code-propagation shape, but npdev.schema.lifecycle.mode=MIGRATE_ONLY
# actually APPLIES the migration (REPORT_ONLY writes nothing) and then still exits before the web
# server binds a port -- see SchemaLifecycleExecutor.exitIfMigrateOnly. This is the one-shot-job
# entry point package 3.2's own done-when asks for: run this alone, before any serving instance
# boots, and B4's wait/refuse machinery never engages because nothing is racing it.
$MigrateOnlyApp = @'
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json
$jar = Get-ChildItem -LiteralPath $plan.appRoot -Recurse -Filter 'FinalExec-*.jar' -ErrorAction SilentlyContinue |
       Where-Object { $_.FullName -like '*[\/]build[\/]libs[\/]*' -and $_.Name -notlike '*-plain.jar' } | Select-Object -First 1
if ($null -eq $jar) { Write-Host 'Runnable jar not found. Run Build-App.ps1 first.' -ForegroundColor Red; exit 1 }
Write-Host "Running the schema migration for $($plan.appName) as a one-shot job (MIGRATE_ONLY) -- no serving instance will start..."
$javaArgs = @("-Dnpdev.schema.lifecycle.mode=MIGRATE_ONLY", '-jar', $jar.FullName,
              "--server.port=$($plan.serverPort)", "--spring.profiles.active=$($plan.springProfiles)")
& java @javaArgs
$code = $LASTEXITCODE
if ($code -eq 0) {
  Write-Host "Migration applied (exit 0). Safe to start serving instances now." -ForegroundColor Green
} else {
  Write-Host "Migration did not complete (exit $code) -- see output above for the boundary diagnostic (B4/B5/...)." -ForegroundColor Red
}
exit $code
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Migrate-Only.ps1') -Value $MigrateOnlyApp -Encoding UTF8

# Recovery for a lost Super User key: no network endpoint can safely do this (there's no
# authenticated Super User yet to ask), so this
# requires filesystem/process access to the server -- the appropriate trust boundary for "reissue
# the app's own master credential." Starts the app once with npdev.superuser.force-reissue=true
# (SuperUserBootstrapper revokes any existing Super User credential then issues a fresh one),
# captures the new key straight from this one run's log, then restarts normally.
$ReissueSuperUserKey = $ApiKeyProvisioner + @'
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json
$pidFile = Join-Path $PSScriptRoot 'app.pid'
if (Test-Path -LiteralPath $pidFile) {
  Write-Host 'Stopping the app first...'
  & (Join-Path $PSScriptRoot 'Stop-App.ps1') | Out-Null
}
$startEnv = Join-Path $PSScriptRoot 'Start-Environment.ps1'
if (Test-Path -LiteralPath $startEnv) { & $startEnv }
$jar = Get-ChildItem -LiteralPath $plan.appRoot -Recurse -Filter 'FinalExec-*.jar' -ErrorAction SilentlyContinue |
       Where-Object { $_.FullName -like '*[\/]build[\/]libs[\/]*' -and $_.Name -notlike '*-plain.jar' } | Select-Object -First 1
if ($null -eq $jar) { Write-Host 'Runnable jar not found. Run Build-App.ps1 first.' -ForegroundColor Red; exit 1 }
$logFile = Join-Path $PSScriptRoot 'app.out.log'
$keyFile = Join-Path $plan.appRoot 'secrets\SUPER_USER_KEY.txt'
Remove-Item -LiteralPath $keyFile -Force -ErrorAction SilentlyContinue
Write-Host 'Starting the app once with npdev.superuser.force-reissue=true...'
if ($plan.authMode -ne 'jwt') { Ensure-NpdevApiKey -AppRoot $plan.appRoot }
$args = @('-jar', ('"' + $jar.FullName + '"'), "--server.port=$($plan.serverPort)", "--spring.profiles.active=$($plan.springProfiles)", '--npdev.superuser.force-reissue=true')
$proc = Start-Process -FilePath 'java' -ArgumentList $args -WorkingDirectory $plan.appRoot -PassThru -RedirectStandardOutput $logFile -RedirectStandardError (Join-Path $PSScriptRoot 'app.err.log') -WindowStyle Hidden
$proc.Id | Set-Content -LiteralPath $pidFile -Encoding ascii
$newKey = $null
for ($i = 0; $i -lt 60; $i++) {
  Start-Sleep -Seconds 2
  if (Test-Path -LiteralPath $keyFile) { $newKey = (Get-Content -Raw -LiteralPath $keyFile).Trim(); break }
}
& (Join-Path $PSScriptRoot 'Stop-App.ps1') | Out-Null
if ($null -eq $newKey) {
  Write-Host 'Did not see SUPER_USER_KEY.txt appear in time -- check app.out.log directly.' -ForegroundColor Red
  exit 1
}
Write-Host ''
Write-Host "NEW Super User key saved at $keyFile" -ForegroundColor Green
Write-Host "  $newKey"
Write-Host ''
Write-Host 'Restarting normally...'
& (Join-Path $PSScriptRoot 'Start-App.ps1')
exit 0
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Reissue-SuperUserKey.ps1') -Value $ReissueSuperUserKey -Encoding UTF8

# Status-App.ps1 is emitted by OperationalRunbookEmitter into this same folder (OPS-2); it exits 1 when DOWN.

# Data-driven smoke test: reads ..\Input\smoke-plan.json if present.
$TestApp = $ApiKeyProvisioner + $SignIn + @'
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json
$inputRoot = Join-Path $plan.outRoot 'Input'
$inputDir = Join-Path $inputRoot 'input'
$base = $plan.baseUrl
$headers = $null
if ($plan.authMode -ne 'jwt') {
  Ensure-NpdevApiKey -AppRoot $plan.appRoot
  $headers = @{ 'X-Api-Key' = $env:NPDEV_AUTH_API_KEYS.Split('=', 2)[0] }
}
$report = [ordered]@{ appId = $plan.appId; baseUrl = $base; steps = @(); status = 'FAIL' }
$smokePlanPath = Join-Path $inputRoot 'smoke-plan.json'
$smoke = if (Test-Path -LiteralPath $smokePlanPath) { Get-Content -Raw -LiteralPath $smokePlanPath | ConvertFrom-Json } else { $null }
try {
  if (-not $headers) {
    try { $headers = @{ Authorization = "Bearer $(Get-NpdevSignInToken -BaseUrl $base -AppRoot $plan.appRoot)" } }
    catch { Write-Host $_.Exception.Message -ForegroundColor Red; throw }
  }
  $checks = if ($smoke -and $smoke.checks) { @($smoke.checks) } else { @('/api/flows') }
  foreach ($c in $checks) {
    try { $r = Invoke-RestMethod -Method GET -Uri "$base$c" -Headers $headers -TimeoutSec 10; $report.steps += @{ step = "GET $c"; ok = $true } }
    catch { $report.steps += @{ step = "GET $c"; ok = $false; error = $_.Exception.Message } }
  }
  if ($smoke -and $smoke.steps) {
    foreach ($s in $smoke.steps) {
      $body = Get-Content -Raw -LiteralPath (Join-Path $inputDir $s.payload)
      $uri = "$base/api/flows/$($s.flow)/execute"
      try {
        $res = Invoke-RestMethod -Method POST -Uri $uri -Headers $headers -ContentType 'application/json' -Body $body
        $report.steps += @{ step = "POST $($s.flow)"; ok = $true; status = $res.status }
      } catch {
        $report.steps += @{ step = "POST $($s.flow)"; ok = $false; error = $_.Exception.Message }
      }
    }
  }
  $bad = @($report.steps | Where-Object { -not $_.ok })
  $report.status = if ($bad.Count -eq 0) { 'PASS' } else { 'FAIL' }
} catch {
  $report.steps += @{ step = 'ERROR'; ok = $false; error = $_.Exception.Message }
}
$report | ConvertTo-Json -Depth 30 | Set-Content -LiteralPath (Join-Path $PSScriptRoot 'smoke-test-report.json') -Encoding UTF8
Write-Host "Status: $($report.status)"
$report.steps | ForEach-Object { Write-Host "  [$($_.ok)] $($_.step)" }
if ($report.status -ne 'PASS') { exit 1 }
exit 0
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Test-App.ps1') -Value $TestApp -Encoding UTF8

# docs/REMEDIATION_PLAN.md R-G1: the panel-provenance impact gate (check-panel-provenance-impact.py,
# F4) proved itself live (a real field rename against a real bundle named the exact broken screen)
# but was never wired anywhere runnable -- "the demo proved the gun fires; nobody loaded it." This
# gives it the same home every other lifecycle script already has: it logs in with THIS app's own
# credentials, fetches the live UI-contract bundle, and runs the gate against THIS app's own web/
# source directory (where *.panel.json manifests are authored). A field rename followed by the
# normal rebuild-and-restart now fails here, without anyone remembering to run anything separately.
$CheckProvenance = $ApiKeyProvisioner + $SignIn + @'
$ErrorActionPreference = 'Stop'
$plan = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'app-plan.json') | ConvertFrom-Json

if (-not $plan.webSourceDir -or -not (Test-Path -LiteralPath $plan.webSourceDir)) {
  Write-Host 'No web/ source directory recorded for this app -- nothing to check.' -ForegroundColor Yellow
  exit 0
}
$manifestCount = @(Get-ChildItem -LiteralPath $plan.webSourceDir -Filter '*.panel.json' -ErrorAction SilentlyContinue).Count
if ($manifestCount -eq 0) {
  Write-Host "No *.panel.json manifests under $($plan.webSourceDir) -- nothing to check yet. Run bootstrap-panel-provenance.py to draft one." -ForegroundColor Yellow
  exit 0
}

$base = $plan.baseUrl
$bundleUri = "$base/api/v1/runtime/metadata/ui/bundle"
$bundle = $null
$with = 'X-Api-Key'
$apiKey = $null
if ($plan.authMode -ne 'jwt') {
  Ensure-NpdevApiKey -AppRoot $plan.appRoot
  $apiKey = $env:NPDEV_AUTH_API_KEYS.Split('=', 2)[0]
} else { $with = 'sign-in' }
try {
  $headers = if ($apiKey) { @{ 'X-Api-Key' = $apiKey } }
             else { @{ Authorization = "Bearer $(Get-NpdevSignInToken -BaseUrl $base -AppRoot $plan.appRoot)" } }
  $bundle = Invoke-RestMethod -Method GET -Uri $bundleUri -Headers $headers -TimeoutSec 15
} catch {
  # A bearer token an operator saves at _ops\jwt-token.txt still works, for an account this script cannot sign in
  # (a second sign-in step, an external identity provider).
  $tokenFile = Join-Path $PSScriptRoot 'jwt-token.txt'
  if (Test-Path -LiteralPath $tokenFile) {
    $token = (Get-Content -Raw -LiteralPath $tokenFile).Trim()
    try {
      $bundle = Invoke-RestMethod -Method GET -Uri $bundleUri -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 15
    } catch {
      Write-Host "Bundle fetch failed with both $with and the bearer token in jwt-token.txt: $($_.Exception.Message)" -ForegroundColor Red
      exit 2
    }
  } else {
    Write-Host "Bundle fetch failed with ${with}: $($_.Exception.Message)" -ForegroundColor Red
    Write-Host "If you already have a token for this app, save it to: $tokenFile" -ForegroundColor Yellow
    exit 2
  }
}

$bundlePath = Join-Path $PSScriptRoot 'ui-contract-bundle.json'
$bundle | ConvertTo-Json -Depth 50 | Set-Content -LiteralPath $bundlePath -Encoding UTF8

$py = @('python', 'python3') | Where-Object { Get-Command $_ -ErrorAction SilentlyContinue } | Select-Object -First 1
if (-not $py) { Write-Host 'python not found on PATH.' -ForegroundColor Red; exit 2 }

$gateScript = Join-Path $plan.productRepo 'scripts\quality\check-panel-provenance-impact.py'
if (-not (Test-Path -LiteralPath $gateScript)) { Write-Host "Gate script not found: $gateScript" -ForegroundColor Red; exit 2 }

& $py $gateScript --root $plan.webSourceDir --metadata $bundlePath
exit $LASTEXITCODE
'@
Set-Content -LiteralPath (Join-Path $OpsDir 'Check-Provenance.ps1') -Value $CheckProvenance -Encoding UTF8

$OpsReadme = "# $AppId - operations toolbox`n`nThis is the ONE toolbox (App\_ops); the sibling _ops folder only forwards old names here. All scripts read app-plan.json / resolved-db-plan.json and run with no arguments. Port $ServerPort, base http://localhost:$ServerPort.`n`n| Script | Purpose |`n| --- | --- |`n| Build-App.ps1 | gradle clean build -> FinalExec jar |`n| Start-App.ps1 | start in background, wait for /api/flows |`n| Stop-App.ps1 | stop background app |`n| Status-App.ps1 | report up/down |`n| Test-App.ps1 | data-driven smoke (reads Input\smoke-plan.json); an app with accounts signs in with secrets\FIRST_ADMIN.txt or NPDEV_APP_USERNAME / NPDEV_APP_PASSWORD, as Check-Provenance.ps1 does |`n| Check-Provenance.ps1 | panel-provenance impact gate against the live bundle (docs/REMEDIATION_PLAN.md R-G1); needs the app running (Start-App.ps1 first) |`n`n``````powershell`n.\Build-App.ps1; .\Start-App.ps1; .\Test-App.ps1; .\Check-Provenance.ps1; .\Stop-App.ps1`n```````n`nREG-111: while a step above is running, `App\npdev-run-app-progress.json` (schemaVersion npdev-run-app-progress.v1: phase/updatedAt/pid) advances GENERATE -> BUILD -> BOOT -> READY -- the same shape and file 'npdev run app' writes, so one 'tail -f' works regardless of which entry point is driving the run. Best-effort only; a stalled file that stops updating for longer than the step normally takes is the 'stuck, not just slow' signal.`n"
Set-Content -LiteralPath (Join-Path $OpsDir 'README.md') -Value $OpsReadme -Encoding UTF8

# OPS-2: the wrapper folder ($OutRoot\_ops) is forwarding-only. Removing its two JSON files is what stops
# `npdev monitor scan` from listing it as a SECOND app (it matches the resolved-plan discovery rule).
New-Item -ItemType Directory -Force -Path $LegacyOpsDir | Out-Null
foreach ($stale in 'resolved-db-plan.json', 'app-plan.json') {
  Remove-Item -LiteralPath (Join-Path $LegacyOpsDir $stale) -Force -ErrorAction SilentlyContinue
}
foreach ($name in @('Build-App.ps1', 'Build-FinalApp.ps1', 'Run-FinalApp.ps1', 'Start-App.ps1', 'Stop-App.ps1',
                    'Status-App.ps1', 'Test-App.ps1', 'Smoke-Test.ps1', 'Impact-Only.ps1', 'Migrate-Only.ps1',
                    'Reissue-SuperUserKey.ps1', 'Check-Provenance.ps1', 'Start-Environment.ps1',
                    'Stop-Environment.ps1', 'Status-Environment.ps1')) {
  $shim = "# Moved: the toolbox lives in App\_ops. This forwards.`n& (Join-Path (Split-Path -Parent `$PSScriptRoot) 'App\_ops\$name') @args`nexit `$LASTEXITCODE`n"
  Set-Content -LiteralPath (Join-Path $LegacyOpsDir $name) -Value $shim -Encoding UTF8
}
Set-Content -LiteralPath (Join-Path $LegacyOpsDir 'README.md') -Value 'This folder only forwards. The toolbox is ..\App\_ops.' -Encoding UTF8

# ---- emit interactive app-info page (Property/Value table + copy/open) -----
$companionFiles = @()
if (Test-Path -LiteralPath $WebSrc) { $companionFiles = @(Get-ChildItem -LiteralPath $WebSrc -File | Select-Object -ExpandProperty Name) }
$companionFiles += 'info.html'
$ConsolePort = $ServerPort + 100
$consoleLaunch = if ($ConsoleMode -ne 'none') { "& '$(Join-Path $OpsDir 'Serve-AppConsole.ps1')'" } else { '' }
# Optional info-page rows, left blank/absent unless the app author declared them under
# config.json's "defaults" bag (a free-form settingId -> value map -- no schema change needed).
$loginPath = ''
$homePath = ''
if ($Config.defaults) {
  $loginPathProp = $Config.defaults.PSObject.Properties['auth.loginPath']
  if ($loginPathProp -and $loginPathProp.Value) { $loginPath = "$($loginPathProp.Value)" }
  $homePathProp = $Config.defaults.PSObject.Properties['ui.homePath']
  if ($homePathProp -and $homePathProp.Value) { $homePath = "$($homePathProp.Value)" }
}
$infoArgs = @{
  StaticDir        = (Join-Path $GeneratedAppRoot 'src\main\resources\static')
  AppId            = $AppId
  Port             = $ServerPort
  AppFolder        = $AppFolder
  OutRoot          = $OutRoot
  GeneratedAppRoot = $GeneratedAppRoot
  OpsDir           = $OpsDir
  Engine           = $Engine
  JdbcUrl          = $JdbcUrl
  DbDataRoot       = $DataRoot
  DbName           = "$($DbPlan.resolvedDatabaseName)"
  Flows            = @($Model.flows | ForEach-Object { $_.name })
  Concepts         = @($Model.concepts | ForEach-Object {
    if ($_.PSObject.Properties.Name -contains 'name' -and $_.name) {
      $_.name
    } elseif ($_.PSObject.Properties.Name -contains '$ref') {
      # one-file-per-concept authoring: model.json's concepts array holds $ref
      # pointers, not inline objects, so the name must be read from the target file.
      (Read-JsonFile (Join-Path $StagedInput $_.'$ref')).name
    }
  })
  CompanionFiles   = $companionFiles
  BuilderName      = (Split-Path -Leaf $AppFolder)
  ConsoleLaunch    = $consoleLaunch
  ConsolePort      = $(if ($ConsoleMode -ne 'none') { $ConsolePort } else { 0 })
  LoginPath        = $loginPath
  HomePath         = $homePath
}
& (Join-Path $PSScriptRoot 'New-AppInfoPage.ps1') @infoArgs
Write-Step "Emitted interactive info page: http://localhost:$ServerPort/info.html"

& (Join-Path $PSScriptRoot 'New-ControlPanelPage.ps1') `
  -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') `
  -AppId $AppId -Port $ServerPort -OutRoot $OutRoot
Write-Step "Emitted ControlPanel page: http://localhost:$ServerPort/control-panel.html"

# info.html links to app-tree.html unconditionally, so it must actually exist -- emit it here
# too (cheap: reads model.json/config.json only, no live app/DB needed).
& (Join-Path $PSScriptRoot 'New-AppTreePage.ps1') `
  -AppFolder $AppFolder -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') -AppId $AppId
Write-Step "Emitted app tree page: http://localhost:$ServerPort/app-tree.html"

# New-AppTreePageV2.ps1 is a deliberate sibling fork of New-AppTreePage.ps1 (categorized,
# better-labeled), not a replacement -- both outputs coexist. It was never wired into any
# builder, so app-tree-v2.html only existed after a manual run; emit it here too, same inputs.
& (Join-Path $PSScriptRoot 'New-AppTreePageV2.ps1') `
  -AppFolder $AppFolder -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') -AppId $AppId
Write-Step "Emitted app tree v2 page: http://localhost:$ServerPort/app-tree-v2.html"

# info.html links to agent-prompter.html unconditionally too -- same reasoning as app-tree.html
# above. Cheap: no per-app data at generation time, everything it shows is fetched at page-load
# from app-tree.json/info.json.
& (Join-Path $PSScriptRoot 'New-AgentPrompterPage.ps1') `
  -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') -AppId $AppId
Write-Step "Emitted Agent Prompter page: http://localhost:$ServerPort/agent-prompter.html"

# RC-A5 (Move 14 Phase B item B3): the generated properties admin surface -- one section per
# scope, one control per property, widget from type, settableAt-gated, effective value + source
# shown inline (A3's explain). Cheap to always emit (reads nothing live); the page itself renders
# "no properties declared" gracefully for an app whose model declares none.
& (Join-Path $PSScriptRoot 'New-PropertiesAdminPage.ps1') `
  -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') -AppId $AppId
Write-Step "Emitted properties admin page: http://localhost:$ServerPort/properties.html"

# VERIFICATION_PANEL_AND_PROBE_PLAN 2026-08-27 Phase 4: the app's own READ-ONLY verification panel
# (operations + browser routines + last-known results, from _ops) -- the emitted-app half of the
# panel contract, same schema the repo's `npdev verify --panel` emits.
& (Join-Path $PSScriptRoot 'New-VerificationPanelPage.ps1') `
  -StaticDir (Join-Path $GeneratedAppRoot 'src\main\resources\static') `
  -OpsDir $OpsDir -AppId $AppId
Write-Step "Emitted verification panel page: http://localhost:$ServerPort/verification.html"

# ---- emit the local control console (if enabled in config.console.mode) -----
if ($ConsoleMode -ne 'none') {
  & (Join-Path $PSScriptRoot 'New-AppConsole.ps1') -OpsDir $OpsDir -AppId $AppId -ConsolePort $ConsolePort -OutRoot $OutRoot -Mode $ConsoleMode
  Write-Step "Emitted local console (mode=$ConsoleMode): & '$OpsDir\Serve-AppConsole.ps1'  ->  http://127.0.0.1:$ConsolePort/"
}

$DirectReportPath = Join-Path $OutRoot 'generator-direct-java-report.json'
$DirectReport = if (Test-Path -LiteralPath $DirectReportPath) { Read-JsonFile $DirectReportPath } else { $null }
Write-JsonFile ([ordered]@{
  schemaVersion = 'npdev-appgen-build-report.v1'; generatedAt = (Get-Date).ToString('o')
  appId = $AppId; appFolder = $AppFolder; outRoot = $OutRoot; generatedAppRoot = $GeneratedAppRoot
  serverPort = $ServerPort; generatorExitCode = $GeneratorExit; generator = $DirectReport
  runtimeHostLibs = $LibsResult; opsDir = $OpsDir; generateOnly = [bool]$GenerateOnly
}) (Join-Path $OutRoot 'build-app-report.json')

Write-Host ''
Write-Host "$AppId generation complete." -ForegroundColor Green
Write-Host "Output root : $OutRoot"
Write-Host "Ops toolbox : $OpsDir"
Write-Host "Libs        : $($LibsResult.status)"
if (-not $GenerateOnly) {
  Write-Host 'Next:'
  Write-Host "  & '$OpsDir\Build-App.ps1'"
  Write-Host "  & '$OpsDir\Start-App.ps1'"
  Write-Host "  & '$OpsDir\Test-App.ps1'"
  Write-Host "  & '$OpsDir\Impact-Only.ps1'   (pre-deploy: impact vs. the live database, zero writes)"
  Write-Host "  & '$OpsDir\Migrate-Only.ps1'  (one-shot job: apply the migration, exit before serving)"
}
if ($ImpactOnly) {
  if ($GenerateOnly) { Write-Host '-ImpactOnly has no effect combined with -GenerateOnly (no jar would exist to run).' -ForegroundColor Yellow; exit 1 }
  Write-Step "-ImpactOnly: building $AppId, then running it once against its live database in REPORT_ONLY mode (zero writes)..."
  & (Join-Path $OpsDir 'Build-App.ps1')
  if ($LASTEXITCODE -ne 0) { Write-Host 'Build failed; cannot compute impact.' -ForegroundColor Red; exit $LASTEXITCODE }
  & (Join-Path $OpsDir 'Impact-Only.ps1')
  exit $LASTEXITCODE
}
if ($MigrateOnly) {
  if ($GenerateOnly) { Write-Host '-MigrateOnly has no effect combined with -GenerateOnly (no jar would exist to run).' -ForegroundColor Yellow; exit 1 }
  Write-Step "-MigrateOnly: building $AppId, then running it once as a MIGRATE_ONLY one-shot job..."
  & (Join-Path $OpsDir 'Build-App.ps1')
  if ($LASTEXITCODE -ne 0) { Write-Host 'Build failed; cannot migrate.' -ForegroundColor Red; exit $LASTEXITCODE }
  & (Join-Path $OpsDir 'Migrate-Only.ps1')
  exit $LASTEXITCODE
}
exit 0
