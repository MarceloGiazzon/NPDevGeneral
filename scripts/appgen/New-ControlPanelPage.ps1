<#
.SYNOPSIS
  Emit the ControlPanel page (control-panel.html) into an app's static folder.

.DESCRIPTION
  Sibling to New-AppInfoPage.ps1, same dual-write shape (App module's own static dir, so it's
  served at http://localhost:<port>/control-panel.html when the app is running, plus a copy at
  OutRoot for reference). Unlike info.html, this page is authenticated and action-capable: it
  talks to the Super User-gated ControlPanel endpoints (TenantAdminController, DataSeedAdminController,
  ControlPanelAdminUserController) using the X-Super-User-Key header, completely independent of the
  app's own business auth.mode. Emitted for every app, unconditionally -- the ControlPanel is meant
  to always be present, unlike business Login which stays optional per app.

  Written for a non-specialist first-time user: a "Quick Start" guided flow (create a workspace +
  load starter data + create its first login, as one step-by-step action) is the primary path;
  the underlying tenant/seed/user primitives are still available individually under a collapsed
  "Advanced" section for return visits, each with a plain-language explanation of what it does.

  Must write into the App module's own src/main/resources/static (NOT npdev-generated/, which the
  runtime strict-execution validator hashes). See appgen-finalapp-recipe memory.
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)][string]$StaticDir,
  [Parameter(Mandatory = $true)][string]$AppId,
  [Parameter(Mandatory = $true)][int]$Port,
  [Parameter(Mandatory = $true)][string]$OutRoot
)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force -Path $StaticDir | Out-Null
$base = "http://localhost:$Port"

# LOTE 3 / S0b: ONE source for this page -- the template the Python port (npdev_static_pages.py) also reads.
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\control-panel.html.tpl')

$html = $tpl.Replace('__APP__', $AppId).Replace('__BASE__', $base)
Set-Content -LiteralPath (Join-Path $StaticDir 'control-panel.html') -Value $html -Encoding UTF8
Set-Content -LiteralPath (Join-Path $OutRoot 'control-panel.html') -Value $html -Encoding UTF8
