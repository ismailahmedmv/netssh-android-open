<#
.SYNOPSIS
  Packs the NET SSH app image into an x64 MSIX for the Microsoft Store.

.DESCRIPTION
  Run on x64 Windows with PowerShell 7 and the Windows SDK (MakeAppx, MakePri, and SignTool for
  -TestSign), after building the app image:

    cd desktop
    ./gradlew.bat :app:createDistributable
    pwsh msix/build-msix.ps1            # for the Store, unsigned: the Store signs it
    pwsh msix/build-msix.ps1 -TestSign  # for trying on a PC, never for upload

  The package goes to desktop/build/msix/.

  The identity comes from Partner Center (Product management > Product identity) and has no
  default. Give all three values as parameters or as the environment variables MSIX_IDENTITY_NAME,
  MSIX_PUBLISHER and MSIX_PUBLISHER_DISPLAY_NAME.

  -TestSign signs with a new self-signed certificate and writes its .cer beside the package. With
  no identity given it uses a test identity that the Store can't accept.
#>
[CmdletBinding()]
param(
  [string] $IdentityName = $env:MSIX_IDENTITY_NAME,
  [string] $Publisher = $env:MSIX_PUBLISHER,
  [string] $PublisherDisplayName = $env:MSIX_PUBLISHER_DISPLAY_NAME,
  [string] $AppImage,
  [switch] $TestSign
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$Desktop = Split-Path -Parent $PSScriptRoot
$Out = Join-Path $Desktop "build/msix"
$Exe = "NET SSH.exe"
if (-not $AppImage) { $AppImage = Join-Path $Desktop "app/build/compose/binaries/main/app/NET SSH" }

# 1. Identity.
$given = [ordered]@{
  MSIX_IDENTITY_NAME = "$IdentityName".Trim()
  MSIX_PUBLISHER = "$Publisher".Trim()
  MSIX_PUBLISHER_DISPLAY_NAME = "$PublisherDisplayName".Trim()
}
$missing = @($given.Keys | Where-Object { -not $given[$_] })
if ($TestSign -and $missing.Count -eq 3) {
  $given.MSIX_IDENTITY_NAME = "TEST.NETSSH.NotForStore"
  $given.MSIX_PUBLISHER = "CN=NET SSH test only"
  $given.MSIX_PUBLISHER_DISPLAY_NAME = "TEST BUILD, not for the Store"
  $missing = @()
}
if ($missing.Count) {
  throw "Missing identity: $($missing -join ', '). Copy the values from Partner Center > Product management > Product identity, or use -TestSign without any of them for a test package."
}
if ($given.MSIX_IDENTITY_NAME -notmatch '^[A-Za-z0-9.-]{3,50}$') { throw "MSIX_IDENTITY_NAME must be 3 to 50 letters, digits, dots or hyphens" }
if ($given.MSIX_PUBLISHER -notmatch '^CN=.+') { throw "MSIX_PUBLISHER must start with CN=" }

# 2. Version: appVersion x.y.z from gradle.properties, plus .0 (the Store wants the last number to be 0).
$properties = Get-Content (Join-Path $Desktop "gradle.properties") -Raw
if ($properties -notmatch '(?m)^\s*appVersion\s*=\s*([1-9]\d*\.\d+\.\d+)\s*$') { throw "desktop/gradle.properties needs appVersion=x.y.z, with x at least 1" }
$appVersion = $Matches[1]
$version = "$appVersion.0"

# 3. The app image: there, x64, and of this version.
$exePath = Join-Path $AppImage $Exe
foreach ($part in $Exe, "app", "runtime") {
  if (-not (Test-Path -LiteralPath (Join-Path $AppImage $part))) { throw "'$part' not found in $AppImage. Run ./gradlew.bat :app:createDistributable on Windows first." }
}
$bytes = [System.IO.File]::ReadAllBytes($exePath)
$machine = [BitConverter]::ToUInt16($bytes, [BitConverter]::ToInt32($bytes, 0x3C) + 4)
if ($machine -ne 0x8664) { throw "$Exe is not an x64 program. Build it with an x64 JDK." }
$cfg = Get-Content -LiteralPath (Join-Path $AppImage "app/NET SSH.cfg") -Raw
if ($cfg -match 'jpackage\.app-version=(\S+)' -and $Matches[1] -ne $appVersion) { throw "The app image is version $($Matches[1]), not $appVersion. Run createDistributable again." }

# The newest installed Windows SDK that has the tool.
function Find-SdkTool([string] $name) {
  $found = Get-ChildItem (Join-Path ${env:ProgramFiles(x86)} "Windows Kits/10/bin") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^10\.[\d.]+$' } |
    Sort-Object { [version]$_.Name } -Descending |
    ForEach-Object { Join-Path $_.FullName "x64/$name" } |
    Where-Object { Test-Path -LiteralPath $_ } |
    Select-Object -First 1
  if (-not $found) { throw "$name not found: install the Windows SDK" }
  return $found
}
function Invoke-Tool([string] $tool, [string[]] $toolArgs) {
  & $tool @toolArgs | Out-Host
  if ($LASTEXITCODE -ne 0) { throw "$(Split-Path -Leaf $tool) failed ($LASTEXITCODE)" }
}
$makeAppx = Find-SdkTool "makeappx.exe"
$makePri = Find-SdkTool "makepri.exe"

# 4. Images and manifest, in a folder of their own so that MakePri doesn't index the Java runtime.
$work = Join-Path $Out "work"
if (Test-Path $work) { Remove-Item $work -Recurse -Force }
$base = Join-Path $work "base"
New-Item -ItemType Directory -Force -Path $base | Out-Null
Copy-Item (Join-Path $PSScriptRoot "Assets") (Join-Path $base "Assets") -Recurse

$manifest = Get-Content (Join-Path $PSScriptRoot "AppxManifest.xml") -Raw
$values = @{
  IDENTITY_NAME = $given.MSIX_IDENTITY_NAME
  PUBLISHER = $given.MSIX_PUBLISHER
  PUBLISHER_DISPLAY_NAME = $given.MSIX_PUBLISHER_DISPLAY_NAME
  VERSION = $version
}
foreach ($key in $values.Keys) { $manifest = $manifest.Replace("{{$key}}", [System.Security.SecurityElement]::Escape($values[$key])) }
if ($manifest -match '\{\{[A-Z_]+\}\}') { throw "AppxManifest.xml has a value this script doesn't fill: $($Matches[0])" }
[xml]$manifest | Out-Null
$manifestPath = Join-Path $base "AppxManifest.xml"
[System.IO.File]::WriteAllText($manifestPath, $manifest, [System.Text.UTF8Encoding]::new($false))

# 5. resources.pri, the index of the images. Without <packaging>, all scales stay in this one package.
$priConfig = Join-Path $work "priconfig.xml"
Invoke-Tool $makePri @("createconfig", "/cf", $priConfig, "/dq", "en-US", "/pv", "10.0.0", "/o")
$config = [System.Xml.XmlDocument]::new()
$config.Load($priConfig)
foreach ($node in @($config.SelectNodes("//packaging"))) { [void]$node.ParentNode.RemoveChild($node) }
$config.Save($priConfig)
$pri = Join-Path $work "resources.pri"
Invoke-Tool $makePri @("new", "/pr", $base, "/cf", $priConfig, "/mn", $manifestPath, "/of", $pri, "/o")

# 6. The whole package folder, packed.
$layout = Join-Path $work "layout"
Copy-Item -LiteralPath $AppImage $layout -Recurse
Copy-Item (Join-Path $base "*") $layout -Recurse
Copy-Item $pri $layout
$licenses = Join-Path $layout "licenses"
New-Item -ItemType Directory -Force -Path $licenses | Out-Null
Copy-Item (Join-Path $Desktop "THIRD-PARTY-NOTICES.txt"), (Join-Path $Desktop "jediterm/LICENSE-APACHE-2.0.txt") $licenses
$package = Join-Path $Out "NET-SSH_$($version)_x64$(if ($TestSign) { '_TEST' }).msix"
Invoke-Tool $makeAppx @("pack", "/d", $layout, "/p", $package, "/o")

# 7. Test signing: a certificate with the manifest's publisher as its subject, valid for 3 months.
if ($TestSign) {
  $signTool = Find-SdkTool "signtool.exe"
  $cert = New-SelfSignedCertificate -Type Custom -Subject $given.MSIX_PUBLISHER -KeyUsage DigitalSignature `
    -FriendlyName "NET SSH test signing" -CertStoreLocation "Cert:\CurrentUser\My" `
    -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}") -NotAfter (Get-Date).AddMonths(3)
  try {
    Invoke-Tool $signTool @("sign", "/fd", "SHA256", "/sha1", $cert.Thumbprint, "/s", "My", $package)
    [System.IO.File]::WriteAllBytes((Join-Path $Out "NET-SSH-test-signing.cer"), $cert.RawData)
  } finally {
    Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)" -ErrorAction SilentlyContinue
  }
}

Remove-Item $work -Recurse -Force
"Identity: $($given.MSIX_IDENTITY_NAME), $($given.MSIX_PUBLISHER) ($($given.MSIX_PUBLISHER_DISPLAY_NAME))"
"Version:  $version"
"Package:  $package"
if ($TestSign) { "TEST package: for trying on a PC only. Never upload it." }
