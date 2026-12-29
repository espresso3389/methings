$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }
$ndkRoot = if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME } else {
    Get-ChildItem "$sdk\ndk" -Directory | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $ndkRoot) { throw "Android NDK not found under $sdk\ndk" }

$toolchainBin = "$ndkRoot\toolchains\llvm\prebuilt\windows-x86_64\bin"
$linker = "$toolchainBin\aarch64-linux-android30-clang.cmd"
if (-not (Test-Path $linker)) { throw "NDK clang linker not found at $linker" }

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $linker
$env:CC_aarch64_linux_android = $linker
$env:AR_aarch64_linux_android = "$toolchainBin\llvm-ar.exe"

Push-Location $scriptDir
try {
    cargo build --release --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $outDir = Join-Path $scriptDir "..\..\app\src\main\jniLibs\arm64-v8a"
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    Copy-Item "$scriptDir\target\aarch64-linux-android\release\libtinyasr_jni.so" "$outDir\libtinyasr_jni.so" -Force
    $size = (Get-Item "$outDir\libtinyasr_jni.so").Length
    Write-Output "Built $outDir\libtinyasr_jni.so ($size bytes)"
} finally {
    Pop-Location
}
