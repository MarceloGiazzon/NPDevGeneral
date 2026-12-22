<#
.SYNOPSIS
  Prime a working session: refresh the AI indexes, print one screen of orientation.

.DESCRIPTION
  A cold session spends its first dozen tool calls rediscovering what branch it is
  on, what is dirty, what is open, and where things are. Each of those calls is
  billed the full context, so the discovery is expensive precisely when the
  session is cheapest to steer.

  This script answers all of it in ONE call, and refreshes the two indexes that
  let later work grep instead of read.

  Deliberately terse: the output is meant to be read into an AI session's
  context once, so every line has to earn its place. Nothing here is a status
  register -- it is all derived live, and nothing is written into the repo.

.PARAMETER SkipIndexes
  Skip the symbol-map and knowledge-index rebuilds (they take a few seconds).

.PARAMETER SkipDashboard
  Skip the dashboard digest (a fast build of scripts/dashboard/build_dashboard.py, about 7 s).

.EXAMPLE
  pwsh -NoProfile -File scripts/ai/Prepare-Session.ps1
#>
[CmdletBinding()]
param(
    [switch] $SkipIndexes,
    [switch] $SkipDashboard
)

$ErrorActionPreference = 'Stop'

# npdev-build-root-resolution: identify the repo by its CONTENTS, never by name (REG-144).
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
foreach ($m in 'NPDevContract', 'NPDevGenerator', 'NPDevKernel') {
    if (-not (Test-Path (Join-Path $repo $m))) {
        throw "not the repo root (missing $m): $repo"
    }
}
Push-Location $repo
try {
    Write-Host ''
    Write-Host '=== NPDev session prep ===' -ForegroundColor Cyan

    # --- handoff from the last session -----------------------------------
    # The single most valuable thing to show first: where the previous session
    # stopped. Written by Close-Session.ps1, kept outside the repo because a
    # handoff is working state, not documentation.
    $stateDir = if ($env:NPDEV_SESSION_STATE_DIR) { $env:NPDEV_SESSION_STATE_DIR }
    else { Join-Path (Split-Path -Parent $repo) 'History\session-state' }
    $statePath = Join-Path $stateDir 'current.json'
    if (Test-Path $statePath) {
        try {
            $s = Get-Content $statePath -Raw | ConvertFrom-Json
            # ConvertFrom-Json turns an ISO-8601 string back into a DateTime, which then
            # renders in the local culture -- so re-parsing it fails under pt-BR. Accept
            # whichever type came back rather than assuming a string.
            $closed = if ($s.closedAt -is [datetime]) {
                $s.closedAt
            } else {
                [datetime]::Parse([string]$s.closedAt, [cultureinfo]::InvariantCulture,
                                  [System.Globalization.DateTimeStyles]::RoundtripKind)
            }
            $age = [math]::Round(((Get-Date).ToUniversalTime() - $closed.ToUniversalTime()).TotalHours, 1)
            Write-Host ''
            Write-Host ("--- last session closed {0}h ago, at {1} ---" -f $age, $s.head) -ForegroundColor Green
            Write-Host ("did       {0}" -f $s.summary)
            Write-Host ("NEXT      {0}" -f $s.nextStep) -ForegroundColor Green
            if ($s.plan)     { Write-Host ("plan      {0}" -f $s.plan) }
            if ($s.blocked)  { Write-Host ("BLOCKED   {0}" -f $s.blocked) -ForegroundColor Yellow }
            if ($s.verified) { Write-Host ("verified  {0}" -f $s.verified) }
            Write-Host ''
        } catch {
            Write-Host 'handoff  (unreadable, ignoring)' -ForegroundColor DarkGray
        }
    }

    # --- git -------------------------------------------------------------
    $branch = (git rev-parse --abbrev-ref HEAD 2>$null)
    $head = (git log -1 --format='%h %s' 2>$null)
    $dirty = @(git status --porcelain 2>$null)
    $ahead = (git rev-list --count '@{u}..HEAD' 2>$null)

    Write-Host ("branch   {0}" -f $branch)
    Write-Host ("head     {0}" -f $head)
    if ($dirty.Count -gt 0) {
        Write-Host ("dirty    {0} file(s)" -f $dirty.Count) -ForegroundColor Yellow
        $dirty | Select-Object -First 8 | ForEach-Object { Write-Host "           $_" }
        if ($dirty.Count -gt 8) { Write-Host ("           ... {0} more" -f ($dirty.Count - 8)) }
    } else {
        Write-Host 'dirty    clean'
    }
    if ($ahead -and $ahead -ne '0') {
        Write-Host ("unpushed {0} commit(s)" -f $ahead) -ForegroundColor Yellow
    }

    # --- stale worktrees -------------------------------------------------
    # git prints forward slashes; $repo carries the platform separator.
    $repoSlash = $repo.Replace('\', '/')
    $wt = @(@(git worktree list 2>$null) | Where-Object {
        $_.Replace('\', '/') -notmatch ('^' + [regex]::Escape($repoSlash) + '\s')
    })
    if ($wt.Count -gt 0) {
        Write-Host ("worktree {0} extra (stale ones slow commits to 8-13 min)" -f $wt.Count) -ForegroundColor Yellow
        $wt | ForEach-Object { Write-Host "           $_" }
    }

    # --- ledger ----------------------------------------------------------
    # Open items are one file each; closed items are one line each in ledger/closed.yml.
    $items = @(Get-ChildItem -Path (Join-Path $repo 'ledger/items') -Filter '*.yml' -ErrorAction SilentlyContinue)
    $closedFile = Join-Path $repo 'ledger/closed.yml'
    $closed = @(if (Test-Path -LiteralPath $closedFile) { Get-Content -LiteralPath $closedFile | Where-Object { $_ -match '^[A-Za-z0-9][A-Za-z0-9._-]*: \{' } })
    if ($items.Count + $closed.Count -gt 0) {
        $open = @($items | Where-Object {
            $t = Get-Content $_.FullName -Raw -ErrorAction SilentlyContinue
            $t -match '(?m)^status:\s*(OPEN|PARTIAL|IN_PROGRESS)\b'
        })
        Write-Host ("ledger   {0} items, {1} open (OPEN/PARTIAL/IN_PROGRESS)" -f ($items.Count + $closed.Count), $open.Count)
        $open | Select-Object -First 10 | ForEach-Object { Write-Host ("           " + $_.BaseName) }
        if ($open.Count -gt 10) { Write-Host ("           ... {0} more" -f ($open.Count - 10)) }
    }

    # Ubuntu ships only `python3` unless python-is-python3 is installed.
    $python = (Get-Command python, python3 -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source
    $buildRoot = if ($env:NPDEV_BUILD_ROOT) { $env:NPDEV_BUILD_ROOT } else { Join-Path (Split-Path -Parent $repo) 'Build' }

    # --- dashboard digest (owner decision 2026-12-11, plan task F5.3) ------
    # The fast build (~7 s): beta %, what waits for the owner, what is blocked, red CI/gates, plan %. It writes to
    # <Build>/dashboard/prep so the full page in <Build>/dashboard keeps its command checks; it never writes history.
    # Plans come from NPDEV_PLANS_ROOT, else the one sibling folder named *__OutsideRepo (found by pattern, never by
    # this repo's own name).
    if (-not $SkipDashboard) {
        $plansRoot = $env:NPDEV_PLANS_ROOT
        if (-not $plansRoot) {
            $sib = @(Get-ChildItem -Path (Split-Path -Parent $repo) -Directory -Filter '*__OutsideRepo' -ErrorAction SilentlyContinue)
            if ($sib.Count -eq 1) { $plansRoot = $sib[0].FullName }
        }
        $dashArgs = @((Join-Path $repo 'scripts/dashboard/build_dashboard.py'), '--no-commands', '--no-history', '--digest',
                      '--out', (Join-Path $buildRoot 'dashboard/prep'))
        if ($plansRoot) { $dashArgs += @('--plans-root', $plansRoot) }
        Write-Host ''
        Write-Host '--- dashboard (fast build; full page: python scripts/dashboard/build_dashboard.py) ---' -ForegroundColor Cyan
        $digest = @(& $python @dashArgs 2>&1)
        if ($LASTEXITCODE -eq 0) {
            $digest | ForEach-Object { Write-Host $_ }
        } else {
            Write-Host ("dashboard FAILED (exit {0}); last line: {1}" -f $LASTEXITCODE, ($digest | Select-Object -Last 1)) -ForegroundColor Red
        }
    }

    # --- indexes ---------------------------------------------------------
    if (-not $SkipIndexes) {
        Write-Host ''
        Write-Host 'refreshing indexes...' -ForegroundColor DarkGray
        & $python (Join-Path $repo 'scripts/ai/build_symbol_map.py') --quiet
        if ($LASTEXITCODE -eq 0) { Write-Host '  symbol map    ok' } else { Write-Host '  symbol map    FAILED' -ForegroundColor Red }

        & $python (Join-Path $repo 'scripts/ai/build_knowledge.py') 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) { Write-Host '  knowledge     ok' } else { Write-Host '  knowledge     skipped' -ForegroundColor DarkGray }

        & $python (Join-Path $repo 'scripts/ai/build_open_state.py') 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) { Write-Host '  open state    ok' } else { Write-Host '  open state    FAILED' -ForegroundColor Red }
    }

    # --- where the indexes landed ----------------------------------------
    Write-Host ''
    Write-Host 'grep these instead of reading files whole:' -ForegroundColor Cyan
    Write-Host ("  {0}\npdev-ai\symbol-map.txt" -f $buildRoot)
    Write-Host ''
    Write-Host ''
    Write-Host 'every open item and boundary, in one file:' -ForegroundColor Cyan
    Write-Host '  ledger/session-state/open-state.md'
    Write-Host ''
    Write-Host 'wrap long runs so only the verdict enters context:' -ForegroundColor Cyan
    Write-Host '  python scripts/ai/run_digest.py -- <command>'
    Write-Host ''
}
finally {
    Pop-Location
}
