<#
.SYNOPSIS
  Emit properties.html -- RC-A5's generated admin surface for the scoped-property cascade.

.DESCRIPTION
  Move 14 Phase B item B3 (RC-A5): "generate the screen from the declarations -- one section per
  scope, one control per property, widget from type, visible only where settableAt allows, effective
  value and source scope shown inline (A3's explain)."

  A static, self-contained HTML+JS page calling the live REST surface PropertyResolverController
  exposes (GET /api/properties, GET /api/properties/scopes, GET/PUT /api/properties/{key}) -- open to
  every authenticated user regardless of role (REG-114's fix), so this page works for a plain user
  viewing/editing their own scope, not just an admin. A small embedded login form obtains a bearer
  token (this app's auth.mode is per-app; JWT apps need one, apikey apps can leave it blank and rely
  on a configured X-Api-Key instead -- see the note rendered in the page itself).

  Must write into the App module's own src/main/resources/static (NOT npdev-generated/, which the
  runtime strict-execution validator hashes) -- same boundary every other hand-emitted page in this
  toolbox already respects.

.EXAMPLE
  & 'D:\WorkSpace\NPDev\NPDev_General\scripts\appgen\New-PropertiesAdminPage.ps1' `
    -StaticDir 'D:\WorkSpace\NPDev\Build\generated-finalapps\wmsoffice\App\src\main\resources\static' `
    -AppId 'wmsoffice'
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)][string]$StaticDir,
  [string]$AppId = ''
)
$ErrorActionPreference = 'Stop'

New-Item -ItemType Directory -Force -Path $StaticDir | Out-Null

# LOTE 3 / S0b: ONE source for this page -- the template the Python port (npdev_static_pages.py) also reads.
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\properties.html.tpl')
$html = $tpl.Replace('__APP__', $AppId)
Set-Content -LiteralPath (Join-Path $StaticDir 'properties.html') -Value $html -Encoding UTF8
