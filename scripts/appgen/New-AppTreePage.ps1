<#
.SYNOPSIS
  Emit a read-only, COMPLETE tree-view page (app-tree.html + app-tree.json) for an app.

.DESCRIPTION
  Standalone, run-on-demand companion to New-AppInfoPage.ps1. Reads an app's own
  definition (its definition/ subfolder for an AppGen app, or a flat model.json/config.json
  at $AppFolder itself for an installer/`npdev dev`-created app -- auto-detected, see below;
  NOT the generator's staged/compiled output) and writes a JSON document plus an HTML page
  that renders the ENTIRE app definition as an expand/collapse tree -- read-only, no editing.

  Design premise: ALL of an app's definition should be visible in the tree. Rather than
  hand-pick a handful of sections, this script:
    * fully resolves every "$ref" in model.json (packs, concepts, flows, panels, ...) so
      the complete, inlined model is emitted;
    * loads every sibling definition file (config, pages, menu, db, trusted sources, seeds);
    * attaches the source code of code-bearing objects -- custom-capability Java plugins and
      app widget scripts -- so they can be read in an in-page code viewer.

  The HTML renders this generically: objects become branches, arrays become branches whose
  items are labelled by their name/label/title/id, scalars become "key: value" leaves, and
  any multi-line / code-like string (Java source, CEL expressions, SQL, templates, ...)
  renders in a collapsible code viewer. A search box filters the tree. Re-run any time the
  definition changes and reload app-tree.html -- nothing else needs rebuilding.

  Must write into the App module's own src/main/resources/static (NOT npdev-generated/,
  which the runtime strict-execution validator hashes). See appgen-finalapp-recipe memory.

.EXAMPLE
  & 'D:\WorkSpace\NPDev\NPDev_General\scripts\appgen\New-AppTreePage.ps1' `
    -AppFolder 'D:\WorkSpace\NPDev\Definitions\AppGen\apps\_official\WmsOffice' `
    -StaticDir 'D:\WorkSpace\NPDev\Build\generated-finalapps\WmsOffice\App\src\main\resources\static'
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)][string]$AppFolder,
  [Parameter(Mandatory = $true)][string]$StaticDir,
  [string]$AppId = ''
)
$ErrorActionPreference = 'Stop'

# ---- no machine path leaves this script (O7 / REG-375; token npdev-neutral-machine-path) ---------------
# app-tree*.json and app-files.json carry the app's definition verbatim, so they also carried `$schema`
# and the generator config's root / outputRoot -- absolute paths of the machine that built the app.
# Everything those files hold is rewritten to a relative or neutral form before it is written: a
# *.schema.json reference keeps its schemas/... tail, any other absolute path becomes
# <local-path>/<last segment>. Twin of npdev_static_pages.py (_scrub_machine_paths): same patterns, same
# neutral form (twin-pair rule neutral-machine-path-three-emitters). The server also refuses these files
# without the Super user key (AppSourceGuardFilter) -- this is the second, independent half.
$script:NeutralRoot = '<local-path>'
$script:PathBody = '[^\s"''<>|*?`]*'
$script:PathLast = '[^\s"''<>|*?`.,;:!)\]}\\]'
$script:EmbeddedPathPattern = (
  '(?<=["''])[A-Za-z]:[\\/](?:[^"''\\\r\n]|\\.)*(?=["''])' +
  '|(?<![A-Za-z0-9])[A-Za-z]:[\\/](?:' + $script:PathBody + $script:PathLast + ')?' +
  '|(?<![\\\w."''])\\\\[\w.$-]+\\' + $script:PathBody + $script:PathLast +
  '|(?<![\\\w.])\\\\\\\\[\w.$-]+\\\\' + $script:PathBody + $script:PathLast +
  '|(?<![\w.:/-])/(?:home|Users)/[^/\s"''<>|*?`]+/' + $script:PathBody + $script:PathLast +
  '|(?<![\w.:/-])/mnt/[A-Za-z]/' + $script:PathBody + $script:PathLast)
$script:WholeDrivePathPattern = '^\s*(?:[A-Za-z]:[\\/]|\\\\[\w.$-]+\\)[^\r\n]{0,258}$'

function ConvertTo-NeutralPath {
  param([string]$Path)
  $parts = @([regex]::Split($Path, '[\\/]+') | Where-Object { $_ -ne '' })
  if ($parts.Count -eq 0) { return $script:NeutralRoot }
  $last = $parts[$parts.Count - 1]
  if ($last.ToLowerInvariant().EndsWith('.schema.json')) {
    for ($i = $parts.Count - 1; $i -ge 0; $i--) {
      if ($parts[$i].ToLowerInvariant() -eq 'schemas') { return ($parts[$i..($parts.Count - 1)] -join '/') }
    }
  }
  if ($parts.Count -eq 1 -or $last.EndsWith(':')) { return $script:NeutralRoot }
  return ($script:NeutralRoot + '/' + $last)
}

# Free text (a file's content, a note): every embedded machine path is neutralised.
function Convert-ToNeutralText {
  param([string]$Text)
  if ([string]::IsNullOrEmpty($Text)) { return $Text }
  $evaluator = [System.Text.RegularExpressions.MatchEvaluator]{ param($m) ConvertTo-NeutralPath $m.Value }
  return [regex]::Replace($Text, $script:EmbeddedPathPattern, $evaluator)
}

# A JSON string value: a value that IS a drive path (root, outputRoot, $schema) is taken whole so a space
# inside it cannot leave a fragment behind; anything else is treated as free text.
function Convert-ToNeutralString {
  param([string]$Text)
  if ([regex]::IsMatch($Text, $script:WholeDrivePathPattern)) { return (ConvertTo-NeutralPath $Text.Trim()) }
  return (Convert-ToNeutralText $Text)
}

# Walks a parsed JSON tree and rewrites every string value in place.
function Hide-MachinePathsInPlace {
  param($Node)
  if ($null -eq $Node -or $Node -is [string]) { return }
  if ($Node -is [System.Management.Automation.PSCustomObject]) {
    foreach ($p in @($Node.PSObject.Properties)) {
      if ($p.Value -is [string]) { $p.Value = Convert-ToNeutralString $p.Value } else { Hide-MachinePathsInPlace $p.Value }
    }
  } elseif ($Node -is [System.Collections.IDictionary]) {
    foreach ($k in @($Node.Keys)) {
      if ($Node[$k] -is [string]) { $Node[$k] = Convert-ToNeutralString $Node[$k] } else { Hide-MachinePathsInPlace $Node[$k] }
    }
  } elseif ($Node -is [System.Collections.IList]) {
    for ($i = 0; $i -lt $Node.Count; $i++) {
      if ($Node[$i] -is [string]) { $Node[$i] = Convert-ToNeutralString $Node[$i] } else { Hide-MachinePathsInPlace $Node[$i] }
    }
  }
}

function Read-JsonFile {
  param([string]$Path)
  if (-not (Test-Path -LiteralPath $Path)) { throw "JSON file not found: $Path" }
  Get-Content -LiteralPath $Path -Raw | ConvertFrom-Json -Depth 100
}

# Two known app layouts: AppGen apps keep model.json/config.json/etc. under a definition/
# subfolder (concepts split one-per-file, packs/, capabilities/, ...); installer/`npdev dev`-created
# apps (e.g. C:\NPDev_Install\Apps\<id>) keep them flat at the app root, no definition/ subfolder at
# all. Auto-detect rather than requiring a flag: prefer definition/model.json when it exists, fall
# back to a flat model.json at $AppFolder itself.
$Definition = Join-Path $AppFolder 'definition'
if (-not (Test-Path -LiteralPath (Join-Path $Definition 'model.json'))) {
  $Definition = $AppFolder
}
$ModelPath  = Join-Path $Definition 'model.json'
$ConfigPath = Join-Path $Definition 'config.json'
foreach ($p in @($AppFolder, $Definition, $ModelPath)) {
  if (-not (Test-Path -LiteralPath $p)) { throw "Required path not found: $p" }
}
$Model  = Read-JsonFile $ModelPath
$Config = if (Test-Path -LiteralPath $ConfigPath) { Read-JsonFile $ConfigPath } else { $null }
if (-not $AppId) { $AppId = "$($Config.scenario.name)" }
if (-not $AppId) { $AppId = "$($Model.model)" }
if (-not $AppId) { $AppId = Split-Path -Leaf $AppFolder }

# ---- recursively resolve every "$ref" against its own containing folder -------
# A $ref node is replaced by the loaded file (itself recursively resolved). Any
# sibling keys on the $ref node (e.g. packs' "as") are preserved.
function Resolve-Refs {
  param($Node, [string]$BaseDir)
  if ($null -eq $Node) { return $null }
  if ($Node -is [string] -or $Node -is [bool] -or $Node -is [ValueType]) { return $Node }
  if ($Node -is [System.Management.Automation.PSCustomObject]) {
    $refProp = $Node.PSObject.Properties | Where-Object { $_.Name -eq '$ref' } | Select-Object -First 1
    if ($refProp -and $refProp.Value) {
      $refPath = Join-Path $BaseDir ("$($refProp.Value)" -replace '/', '\')
      if (Test-Path -LiteralPath $refPath) {
        $loaded   = Read-JsonFile $refPath
        $resolved = Resolve-Refs $loaded (Split-Path -Parent $refPath)
        foreach ($p in $Node.PSObject.Properties) {
          if ($p.Name -ne '$ref' -and ($resolved.PSObject.Properties.Name -notcontains $p.Name)) {
            $resolved | Add-Member -NotePropertyName $p.Name -NotePropertyValue $p.Value -Force
          }
        }
        return $resolved
      }
    }
    $out = [ordered]@{}
    foreach ($p in $Node.PSObject.Properties) {
      if ($p.Name -eq '$schema') { continue }
      $out[$p.Name] = Resolve-Refs $p.Value $BaseDir
    }
    return [pscustomobject]$out
  }
  if ($Node -is [System.Collections.IEnumerable]) {
    return @($Node | ForEach-Object { Resolve-Refs $_ $BaseDir })
  }
  return $Node
}

$resolvedModel = Resolve-Refs $Model $Definition

# ---- gather the source code of code-bearing objects --------------------------
# Custom-capability Java plugins, app widget scripts, and the bespoke web/ UI pages.
# Each file renders in the in-page code viewer; the key keeps the file extension so the
# viewer can tint syntax and show a language pill.
$capSources    = [ordered]@{}
$widgetSources = [ordered]@{}
$webSources    = [ordered]@{}

$capDir = Join-Path $Definition 'capabilities'
if (Test-Path -LiteralPath $capDir) {
  Get-ChildItem -LiteralPath $capDir -Directory | ForEach-Object {
    $pluginPath = Join-Path $_.FullName 'capability.plugin.json'
    if (Test-Path -LiteralPath $pluginPath) {
      $pj = Read-JsonFile $pluginPath
      $srcRoot = $null
      if ($pj.implementation -and $pj.implementation.sourceRoot) {
        $srcRoot = Join-Path $Definition ("$($pj.implementation.sourceRoot)" -replace '/', '\')
      }
      if ($srcRoot -and (Test-Path -LiteralPath $srcRoot)) {
        Get-ChildItem -LiteralPath $srcRoot -Recurse -File -Include *.java, *.kt, *.groovy | ForEach-Object {
          $capSources["$($pj.capability) / $($_.Name)"] = (Get-Content -LiteralPath $_.FullName -Raw)
        }
      }
    }
  }
}

$widgetsDir = Join-Path $Definition 'widgets'
if (Test-Path -LiteralPath $widgetsDir) {
  Get-ChildItem -LiteralPath $widgetsDir -File -Include *.js, *.ts, *.css | ForEach-Object {
    $widgetSources["$($_.Name)"] = (Get-Content -LiteralPath $_.FullName -Raw)
  }
}

# web/ holds the app's bespoke UI screens (custom HTML pages + theme.css). It lives beside
# definition/, under the app folder.
$webDir = Join-Path $AppFolder 'web'
if (Test-Path -LiteralPath $webDir) {
  $webRootLen = $webDir.TrimEnd('\').Length + 1
  Get-ChildItem -LiteralPath $webDir -Recurse -File -Include *.html, *.htm, *.css, *.js | Sort-Object FullName | ForEach-Object {
    $rel = $_.FullName.Substring($webRootLen).Replace('\', '/')
    $webSources[$rel] = (Get-Content -LiteralPath $_.FullName -Raw)
  }
}

# ---- load sibling definition files as their own sections ---------------------
function Load-OptionalJson { param([string]$Name)
  $p = Join-Path $Definition $Name
  if (Test-Path -LiteralPath $p) { return (Resolve-Refs (Read-JsonFile $p) $Definition) }
  return $null
}

$sections = [ordered]@{}
if ($Config) { $sections['Config'] = $Config }
$sections['Model'] = $resolvedModel
$pages = Load-OptionalJson 'pages.json'
if ($null -ne $pages) { $sections['Pages'] = $pages }
$menu = Load-OptionalJson 'menu.json'
if ($null -ne $menu) { $sections['Menu'] = $menu }
$db = Load-OptionalJson 'db.definition.json'
if ($null -ne $db) { $sections['Database'] = $db }
$ts = Load-OptionalJson 'untrusted-extension-manifest.json'
if ($null -ne $ts) { $sections['UntrustedExtensions'] = $ts }

$seedsDir = Join-Path $Definition 'seeds'
if (Test-Path -LiteralPath $seedsDir) {
  $seedObj = [ordered]@{}
  Get-ChildItem -LiteralPath $seedsDir -File -Include *.json | ForEach-Object {
    $seedObj["$($_.Name)"] = (Resolve-Refs (Read-JsonFile $_.FullName) $seedsDir)
  }
  if ($seedObj.Count -gt 0) { $sections['Seeds'] = [pscustomobject]$seedObj }
}

$srcGroups = [ordered]@{}
if ($capSources.Count    -gt 0) { $srcGroups['Capabilities'] = [pscustomobject]$capSources }
if ($widgetSources.Count -gt 0) { $srcGroups['Widgets']      = [pscustomobject]$widgetSources }
if ($webSources.Count    -gt 0) { $srcGroups['Web Pages']    = [pscustomobject]$webSources }
if ($srcGroups.Count     -gt 0) { $sections['SourceCode']    = [pscustomobject]$srcGroups }

$doc = [ordered]@{
  schemaVersion = 'npdev-app-tree.v2'
  appId         = $AppId
  generatedAt   = (Get-Date).ToString('o')
  sections      = [pscustomobject]$sections
}

New-Item -ItemType Directory -Force -Path $StaticDir | Out-Null
Hide-MachinePathsInPlace $doc
$docJson = $doc | ConvertTo-Json -Depth 100
Set-Content -LiteralPath (Join-Path $StaticDir 'app-tree.json') -Value $docJson -Encoding UTF8

# ---- app-files.json: the raw project tree, verbatim, for the "Export all" ZIP -------------
# Unlike app-tree.json (resolved model), this preserves the ACTUAL on-disk file structure --
# one file per concept, capability sources, web pages, packs, etc. -- so the exported ZIP is a
# faithful copy of the app's definition. Text files only; keyed by path relative to the app root.
$textExt = @('*.json','*.java','*.kt','*.groovy','*.js','*.ts','*.mjs','*.css','*.html','*.htm',
             '*.md','*.txt','*.yml','*.yaml','*.xml','*.properties','*.sql','*.csv')
$rootLen = $AppFolder.TrimEnd('\').Length + 1
$projectFiles = New-Object System.Collections.Generic.List[object]
Get-ChildItem -LiteralPath $AppFolder -Recurse -File -Include $textExt |
  Where-Object { $_.FullName -notmatch '\\(build|target|node_modules|\.git|bin|obj)\\' } |
  Sort-Object FullName | ForEach-Object {
    $rel = $_.FullName.Substring($rootLen).Replace('\', '/')
    $projectFiles.Add([ordered]@{ path = $rel; content = (Convert-ToNeutralText (Get-Content -LiteralPath $_.FullName -Raw)) })
  }
$filesArr = $projectFiles.ToArray()
$filesDoc = [ordered]@{
  schemaVersion = 'npdev-app-files.v1'
  appId         = $AppId
  root          = $AppId
  generatedAt   = (Get-Date).ToString('o')
  files         = $filesArr
}
$filesJson = $filesDoc | ConvertTo-Json -Depth 100
Set-Content -LiteralPath (Join-Path $StaticDir 'app-files.json') -Value $filesJson -Encoding UTF8

# LOTE 3 / S0b: ONE source for this page -- the template the Python port (npdev_static_pages.py) also reads.
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\app-tree.html.tpl')
$html = $tpl.Replace('__APP__', $AppId)
Set-Content -LiteralPath (Join-Path $StaticDir 'app-tree.html') -Value $html -Encoding UTF8

Write-Host "Emitted tree page: $(Join-Path $StaticDir 'app-tree.html') (+ app-tree.json)"
