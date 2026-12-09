<#
.SYNOPSIS
  Emit agent-prompter.html -- a primitive test-of-concept page for composing a prompt to hand to
  an external AI tool, describing this app so it can be created or modified.

.DESCRIPTION
  A static, self-contained HTML+JS page, same boundary as every other hand-emitted page in this
  toolbox (New-ControlPanelPage.ps1, New-AppTreePage.ps1, New-PropertiesAdminPage.ps1): written
  into the App module's own src/main/resources/static, never templated with live data at
  generation time. Everything it shows is fetched at PAGE-LOAD time from same-origin static files
  the app already serves unauthenticated, so this one script works unchanged for every app -- no
  per-app parameters beyond where to write it and what name to show before detection runs.

  "Always set with an app" (the design ask this page exists to satisfy): on load it tries
  app-tree.json first (New-AppTreePage.ps1's fully-resolved model -- concepts WITH fields, flows,
  pages, menu), falling back to info.json (always emitted by the core generator, lighter: concept
  and flow NAMES only) if app-tree.json is absent. If neither loads -- opened over file://, or the
  app is not running -- the page falls back to a manual "app name" field instead of silently
  guessing, matching the "if not, have to select one" requirement.

  It composes a text prompt (current model context + a free-text request) and offers Copy to
  clipboard. It can ALSO send that prompt, but never directly: the browser posts to this app's own
  /api/agent-proxy/generate, which is SUPERUSER-gated and holds the provider key server-side (see
  secrets/agent-proxy.env.example). The page never sees a key, never hardcodes a provider endpoint,
  and never sends anything to an app whose operator has not configured one. With no provider
  configured -- the default for every generated app -- it degrades to exactly its previous behaviour:
  compose and copy. "Not configured" is an honest state here, never an error.

  Compose and Send stay separate on purpose: Send transmits the exact text shown in the Prompt box,
  so what the user reads is what leaves the machine.

.EXAMPLE
  & 'D:\WorkSpace\NPDev\NPDev_General\scripts\appgen\New-AgentPrompterPage.ps1' `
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
$tpl = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $PSScriptRoot '..\..\NPDevCli\static_page_templates\agent-prompter.html.tpl')
$html = $tpl.Replace('__APP__', $AppId)
Set-Content -LiteralPath (Join-Path $StaticDir 'agent-prompter.html') -Value $html -Encoding UTF8

Write-Host "Emitted Agent Prompter page: $(Join-Path $StaticDir 'agent-prompter.html')"
