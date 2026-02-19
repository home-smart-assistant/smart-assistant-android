param(
    [string]$ModelName = "sherpa-onnx-vits-zh-ll"
)

$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $PSScriptRoot
$assetsDir = Join-Path $projectRoot "app\src\main\assets"
$tempRoot = Join-Path $projectRoot ".tmp"
$archivePath = Join-Path $tempRoot "$ModelName.tar.bz2"
$extractRoot = Join-Path $tempRoot "extract-tts"
$targetDir = Join-Path $assetsDir $ModelName

if (Test-Path $tempRoot) {
    Remove-Item -Recurse -Force $tempRoot
}

New-Item -ItemType Directory -Force $assetsDir | Out-Null
New-Item -ItemType Directory -Force $extractRoot | Out-Null

$url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$ModelName.tar.bz2"
Write-Host "Downloading: $url"
Invoke-WebRequest -Uri $url -OutFile $archivePath

Write-Host "Extracting model archive..."
tar -xf $archivePath -C $extractRoot

$extractedDir = Join-Path $extractRoot $ModelName
if (!(Test-Path $extractedDir)) {
    throw "Extracted model folder not found: $extractedDir"
}

$modelFile = Join-Path $extractedDir "model.onnx"
if (!(Test-Path $modelFile)) {
    $firstOnnx = Get-ChildItem -Path $extractedDir -Recurse -File -Filter *.onnx |
        Select-Object -First 1
    if ($null -eq $firstOnnx) {
        throw "No .onnx model file found in archive"
    }
    $modelFile = $firstOnnx.FullName
}

$tokensFile = Join-Path $extractedDir "tokens.txt"
if (!(Test-Path $tokensFile)) {
    $tokensCandidate = Get-ChildItem -Path $extractedDir -Recurse -File |
        Where-Object { $_.Name -ieq "tokens.txt" } |
        Select-Object -First 1
    if ($null -eq $tokensCandidate) {
        throw "tokens.txt not found in archive"
    }
    $tokensFile = $tokensCandidate.FullName
}

$lexiconFile = Join-Path $extractedDir "lexicon.txt"
if (!(Test-Path $lexiconFile)) {
    $lexiconCandidate = Get-ChildItem -Path $extractedDir -Recurse -File |
        Where-Object { $_.Name -like "*lexicon*.txt" } |
        Select-Object -First 1
    if ($null -ne $lexiconCandidate) {
        $lexiconFile = $lexiconCandidate.FullName
    } else {
        $lexiconFile = $null
    }
}

$espeakDir = Join-Path $extractedDir "espeak-ng-data"
$dictDir = Join-Path $extractedDir "dict"

if (Test-Path $targetDir) {
    Remove-Item -Recurse -Force $targetDir
}
New-Item -ItemType Directory -Force $targetDir | Out-Null

Copy-Item -Force $modelFile (Join-Path $targetDir "model.onnx")
Copy-Item -Force $tokensFile (Join-Path $targetDir "tokens.txt")

$copied = @("model.onnx", "tokens.txt")

if ($null -ne $lexiconFile -and (Test-Path $lexiconFile)) {
    Copy-Item -Force $lexiconFile (Join-Path $targetDir "lexicon.txt")
    $copied += "lexicon.txt"
}

if (Test-Path $espeakDir) {
    Copy-Item -Recurse -Force $espeakDir (Join-Path $targetDir "espeak-ng-data")
    $copied += "espeak-ng-data/**"
}

if (Test-Path $dictDir) {
    Copy-Item -Recurse -Force $dictDir (Join-Path $targetDir "dict")
    $copied += "dict/**"
}

Remove-Item -Recurse -Force $tempRoot

Write-Host "Done. Files copied to: $targetDir"
Write-Host "Copied files:"
$copied | ForEach-Object { Write-Host "- $_" }
