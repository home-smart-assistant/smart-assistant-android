param(
    [string]$ModelName = "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01"
)

$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $PSScriptRoot
$assetsDir = Join-Path $projectRoot "app\src\main\assets"
$tempRoot = Join-Path $projectRoot ".tmp"
$archivePath = Join-Path $tempRoot "$ModelName.tar.bz2"
$extractRoot = Join-Path $tempRoot "extract-kws"
$targetDir = Join-Path $assetsDir $ModelName

$requiredFiles = @(
    "encoder-epoch-12-avg-2-chunk-16-left-64.onnx",
    "decoder-epoch-12-avg-2-chunk-16-left-64.onnx",
    "joiner-epoch-12-avg-2-chunk-16-left-64.onnx",
    "tokens.txt",
    "keywords.txt"
)

if ($ModelName -ne "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01") {
    throw "当前脚本仅支持模型: sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01"
}

if (Test-Path $tempRoot) {
    Remove-Item -Recurse -Force $tempRoot
}

New-Item -ItemType Directory -Force $assetsDir | Out-Null
New-Item -ItemType Directory -Force $extractRoot | Out-Null

$url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$ModelName.tar.bz2"
Write-Host "Downloading: $url"
Invoke-WebRequest -Uri $url -OutFile $archivePath

Write-Host "Extracting model archive..."
tar -xf $archivePath -C $extractRoot

$extractedDir = Join-Path $extractRoot $ModelName
if (!(Test-Path $extractedDir)) {
    throw "Extracted model folder not found: $extractedDir"
}

foreach ($file in $requiredFiles) {
    $path = Join-Path $extractedDir $file
    if (!(Test-Path $path)) {
        throw "Required file not found in archive: $file"
    }
}

if (Test-Path $targetDir) {
    Remove-Item -Recurse -Force $targetDir
}
New-Item -ItemType Directory -Force $targetDir | Out-Null

foreach ($file in $requiredFiles) {
    Copy-Item -Force (Join-Path $extractedDir $file) (Join-Path $targetDir $file)
}

# Patch keywords.txt for the default wake word.
$keywordsPath = Join-Path $targetDir "keywords.txt"
$defaultKeywordLine = "n ǐ h ǎo n iú n iú @你好牛牛"
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$content = [System.IO.File]::ReadAllText($keywordsPath, [System.Text.Encoding]::UTF8)
if ($content -notmatch "(?m)^.*@你好牛牛\s*$") {
    if (-not $content.EndsWith("`n")) {
        $content += "`r`n"
    }
    $content += "$defaultKeywordLine`r`n"
    [System.IO.File]::WriteAllText($keywordsPath, $content, $utf8NoBom)
    Write-Host "Patched keywords.txt: added default wake word 你好牛牛"
}

Remove-Item -Recurse -Force $tempRoot

Write-Host "Done. Exact files copied to: $targetDir"
Write-Host "Copied files:"
$requiredFiles | ForEach-Object { Write-Host "- $_" }
