<#
.SYNOPSIS
  Emit a read-only, COMPLETE, CATEGORIZED tree-view page (app-tree-v2.html + app-tree-v2.json)
  for an app -- the advanced sibling of New-AppTreePage.ps1.

.DESCRIPTION
  Fork of New-AppTreePage.ps1 (2026-08-16), kept as a SEPARATE script/output so the original
  app-tree.html/.json are untouched -- both are available side by side. Same source data and
  same read-only/no-editing premise; two differences over the original:

  1. Everything -- not just the Model section -- is grouped GeneXus-Knowledge-Base style (2026-08-16
     revision, replacing this script's own first flat-Model-only categorization): a top-level
     Objects / Features / Configs / Tests split, mirroring GeneXus's own KB folder structure
     (Transactions/Web Panels/Procedures as Objects; a Properties/general-config area; a
     tests/checks area). Objects itself splits into Concepts (data shape: concepts, domainTypes,
     aggregates -- GeneXus's Transaction), Panels (every UI surface: autoPanels/panels/
     documents/guidePages/pages.json/menu.json, PLUS their implementation source -- widget JS,
     hand-authored web/ pages, untrusted-extension panel HTML -- GeneXus's Web Panel), and Procedures
     (flows/procedures/conversions, PLUS their Java source -- custom-capability
     plugins, untrusted-extension procedures -- GeneXus's Procedure object). Features holds the
     cross-cutting, non-object DSL wiring (packs, roles, properties, capabilities,
     events, queries, ...). Configs splits into Project General (config.json + the model's own
     identity/meta fields) and DB Engines (db.definition.json). Tests splits into Checks
     (untrusted-extension-manifest.json's policy/expectedOutcome), Scripts (smoke-plan.json, when an
     app has one), and Seed Data (definition/seeds/*.json).
     This is a PURE regroup, not a data change: every key/file this script reads is placed into
     exactly one bucket via an explicit lookup table below; anything the table doesn't recognize
     (a newer DSL addition) surfaces under a top-level "Other" bucket rather than being silently
     dropped -- see CLAUDE.md's REG-108 note on why silent-drop is the one failure mode to design
     out here.
  2. Array items get a real, meaningful label instead of a bare "[0]"/"[1]" index. The original
     script already tried a short, English-only key list (name/label/title/...); this version
     broadens it, adds a generic "first short scalar property, in declared order" fallback (so
     Portuguese-named domain fields like "nome"/"codigo" -- common in this app's own seed data --
     get a real label too, with no per-language key list needed), and only falls back to a
     numbered placeholder ("<parent> #<n>") when an item truly has no scalar to show at all.

  Must write into the App module's own src/main/resources/static (NOT npdev-generated/,
  which the runtime strict-execution validator hashes). See appgen-finalapp-recipe memory.

.EXAMPLE
  & 'D:\WorkSpace\NPDev\NPDev_General\scripts\appgen\New-AppTreePageV2.ps1' `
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
# Custom-capability Java plugins, app widget scripts, trusted-source procedure/panel source, and
# the bespoke web/ UI pages. Each file renders in the in-page code viewer; the key keeps the file
# extension so the viewer can tint syntax and show a language pill.
$capSources     = [ordered]@{}
$widgetSources  = [ordered]@{}
$webSources     = [ordered]@{}
$trustedProcSrc = [ordered]@{}
$trustedPanelSrc = [ordered]@{}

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

# trusted-source/procedure and trusted-source/panel: real GeneXus-shaped "Procedure"/"Panel"
# objects (server-authored, capability-gated) that neither the original app-tree.html nor this
# script's first revision ever surfaced -- a real fidelity gap, closed here.
$trustedDir = Join-Path $Definition 'trusted-source'
$trustedProcDir  = Join-Path $trustedDir 'procedure'
$trustedPanelDir = Join-Path $trustedDir 'panel'
if (Test-Path -LiteralPath $trustedProcDir) {
  Get-ChildItem -LiteralPath $trustedProcDir -File -Include *.java | ForEach-Object {
    $trustedProcSrc[$_.Name] = (Get-Content -LiteralPath $_.FullName -Raw)
  }
}
if (Test-Path -LiteralPath $trustedPanelDir) {
  Get-ChildItem -LiteralPath $trustedPanelDir -File -Include *.html | ForEach-Object {
    $trustedPanelSrc[$_.Name] = (Get-Content -LiteralPath $_.FullName -Raw)
  }
}

# ---- load sibling definition files ---------------------------------------
function Load-OptionalJson { param([string]$Name)
  $p = Join-Path $Definition $Name
  if (Test-Path -LiteralPath $p) { return (Resolve-Refs (Read-JsonFile $p) $Definition) }
  return $null
}
$pages     = Load-OptionalJson 'pages.json'
$menu      = Load-OptionalJson 'menu.json'
$db        = Load-OptionalJson 'db.definition.json'
$ts        = Load-OptionalJson 'untrusted-extension-manifest.json'
$smokePlan = Load-OptionalJson 'smoke-plan.json'

$seedObj = [ordered]@{}
$seedsDir = Join-Path $Definition 'seeds'
if (Test-Path -LiteralPath $seedsDir) {
  Get-ChildItem -LiteralPath $seedsDir -File -Include *.json | ForEach-Object {
    $seedObj["$($_.Name)"] = (Resolve-Refs (Read-JsonFile $_.FullName) $seedsDir)
  }
}

# ---- GeneXus-Knowledge-Base-style grouping ------------------------------------
# Objects (Concepts / Panels / Procedures) -- Features -- Configs (Project General / DB Engines)
# -- Tests (Checks / Scripts / Seed Data). Explicit key -> bucket lookup for the Model's own
# top-level DSL keys (from NPdevContract/schemas/model.schema.json's root property list); every
# other section (config.json, db.definition.json, seeds, source code, trusted-source, ...) is
# placed by hand below it. Any Model key this table doesn't recognize (a DSL addition made after
# this script was written) surfaces under a top-level "Other" bucket -- never silently dropped,
# see CLAUDE.md's REG-108 note.
$ModelKeyToBucket = @{
  # Objects > Concepts -- GeneXus Transaction: the data shape itself.
  concepts            = 'Concepts'
  domainTypes         = 'Concepts'
  aggregates          = 'Concepts'
  # Objects > Panels -- GeneXus Web Panel: UI surfaces.
  autoPanels          = 'Panels'
  panels              = 'Panels'
  documents           = 'Panels'
  guidePages          = 'Panels'
  # Objects > Procedures -- GeneXus Procedure: server-side behavior.
  flows               = 'Procedures'
  procedures          = 'Procedures'
  conversions         = 'Procedures'
  # Features -- cross-cutting DSL wiring, not a concrete KB object.
  packs               = 'Features'
  fragments           = 'Features'
  contexts            = 'Features'
  provides            = 'Features'
  roles               = 'Features'
  propertyScopes      = 'Features'
  properties          = 'Features'
  capabilities        = 'Features'
  events              = 'Features'
  queries             = 'Features'
  ruleProfiles        = 'Features'
  # Configs > Project General -- the model's own identity/meta fields.
  schemaVersion       = 'ProjectGeneral'
  dslVersion          = 'ProjectGeneral'
  namespace           = 'ProjectGeneral'
  model               = 'ProjectGeneral'
  version             = 'ProjectGeneral'
  metadata            = 'ProjectGeneral'
  settings            = 'ProjectGeneral'
  externalAi          = 'ProjectGeneral'
}

function New-Bucket { [ordered]@{} }
$objConcepts  = New-Bucket
$objPanels    = New-Bucket
$objProcs     = New-Bucket
$features     = New-Bucket
$projGeneral  = New-Bucket
$otherModel   = New-Bucket

foreach ($p in $resolvedModel.PSObject.Properties) {
  switch ($ModelKeyToBucket[$p.Name]) {
    'Concepts'      { $objConcepts[$p.Name] = $p.Value }
    'Panels'        { $objPanels[$p.Name]   = $p.Value }
    'Procedures'    { $objProcs[$p.Name]    = $p.Value }
    'Features'      { $features[$p.Name]    = $p.Value }
    'ProjectGeneral'{ $projGeneral[$p.Name] = $p.Value }
    default         { $otherModel[$p.Name]  = $p.Value }
  }
}

# Panels also gets its UI-adjacent siblings: the app's navigation (menu.json), its declared
# companion screens (pages.json), and every piece of PANEL implementation source.
if ($null -ne $menu)  { $objPanels['Menu (navigation)'] = $menu }
if ($null -ne $pages) { $objPanels['Pages (companion screens)'] = $pages }
if ($widgetSources.Count      -gt 0) { $objPanels['Widget source']         = [pscustomobject]$widgetSources }
if ($webSources.Count         -gt 0) { $objPanels['Web page source']       = [pscustomobject]$webSources }
if ($trustedPanelSrc.Count    -gt 0) { $objPanels['Trusted panel source']  = [pscustomobject]$trustedPanelSrc }

# Procedures also gets every piece of PROCEDURE implementation source.
if ($capSources.Count      -gt 0) { $objProcs['Capability source']        = [pscustomobject]$capSources }
if ($trustedProcSrc.Count  -gt 0) { $objProcs['Trusted procedure source'] = [pscustomobject]$trustedProcSrc }

$objects = [ordered]@{}
if ($objConcepts.Count -gt 0) { $objects['Concepts']   = [pscustomobject]$objConcepts }
if ($objPanels.Count   -gt 0) { $objects['Panels']     = [pscustomobject]$objPanels }
if ($objProcs.Count    -gt 0) { $objects['Procedures'] = [pscustomobject]$objProcs }

$configs = [ordered]@{}
$projGeneralOut = [ordered]@{}
if ($Config)              { $projGeneralOut['App Config']    = $Config }
if ($projGeneral.Count -gt 0) { $projGeneralOut['Model Overview'] = [pscustomobject]$projGeneral }
if ($projGeneralOut.Count -gt 0) { $configs['Project General'] = [pscustomobject]$projGeneralOut }
if ($null -ne $db)        { $configs['DB Engines'] = $db }

$tests = [ordered]@{}
if ($null -ne $ts)        { $tests['Checks']    = $ts }
if ($null -ne $smokePlan) { $tests['Scripts']   = $smokePlan }
if ($seedObj.Count -gt 0) { $tests['Seed Data'] = [pscustomobject]$seedObj }

$sections = [ordered]@{}
if ($objects.Count  -gt 0) { $sections['Objects']  = [pscustomobject]$objects }
if ($features.Count -gt 0) { $sections['Features'] = [pscustomobject]$features }
if ($configs.Count  -gt 0) { $sections['Configs']  = [pscustomobject]$configs }
if ($tests.Count    -gt 0) { $sections['Tests']    = [pscustomobject]$tests }
if ($otherModel.Count -gt 0) { $sections['Other']  = [pscustomobject]$otherModel }

$doc = [ordered]@{
  schemaVersion = 'npdev-app-tree.v3'
  appId         = $AppId
  generatedAt   = (Get-Date).ToString('o')
  sections      = [pscustomobject]$sections
}

New-Item -ItemType Directory -Force -Path $StaticDir | Out-Null
Hide-MachinePathsInPlace $doc
$docJson = $doc | ConvertTo-Json -Depth 100
Set-Content -LiteralPath (Join-Path $StaticDir 'app-tree-v2.json') -Value $docJson -Encoding UTF8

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
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\app-tree-v2.html.tpl')
$html = $tpl.Replace('__APP__', $AppId)
Set-Content -LiteralPath (Join-Path $StaticDir 'app-tree-v2.html') -Value $html -Encoding UTF8

Write-Host "Emitted advanced tree page: $(Join-Path $StaticDir 'app-tree-v2.html') (+ app-tree-v2.json)"
