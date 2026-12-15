<#
  File: bin/canoe.ps1
  Purpose: Cross-platform PowerShell launcher for Canoe. Ensures build/canoe.classpath
           and build/libs/canoe.jar exist, then launches canoe.server.CanoeMain directly
           with subcommands (start, status, open, stop) and CLI options.
#>
$ErrorActionPreference = 'Stop'

$CanoeRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$ClasspathFile = Join-Path $CanoeRoot 'build\canoe.classpath'
$JarFile = Join-Path $CanoeRoot 'build\libs\canoe.jar'

if ((-not (Test-Path $ClasspathFile)) -or (-not (Test-Path $JarFile))) {
    $GradleWrapper = if ($IsWindows -or $env:OS -eq 'Windows_NT') {
        Join-Path $CanoeRoot 'gradlew.bat'
    } else {
        Join-Path $CanoeRoot 'gradlew'
    }
    & $GradleWrapper -p $CanoeRoot jar --quiet
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

$Classpath = (Get-Content -Raw -Path $ClasspathFile).Trim()
$JavaExe = if ($env:JAVA_HOME) {
    Join-Path $env:JAVA_HOME 'bin\java'
} else {
    'java'
}

Push-Location $CanoeRoot
try {
    & $JavaExe '-XX:TieredStopAtLevel=1' '-XX:+UseSerialGC' '--enable-native-access=ALL-UNNAMED' '-cp' $Classpath 'canoe.server.CanoeMain' @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
