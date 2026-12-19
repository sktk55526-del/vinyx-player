$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $PSScriptRoot
$RustDir = Join-Path $Root "rust-core"
$AndroidApp = Join-Path $Root "android-app\app\src\main"
$JniLibs = Join-Path $AndroidApp "jniLibs"
$KotlinOut = Join-Path $AndroidApp "java"

$NdkDir = if ($env:NDK_HOME) { $env:NDK_HOME } else { "E:\AndroidDev\sdk\ndk\27.1.12297006" }
$ToolchainBin = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin"

if (-not (Test-Path $ToolchainBin)) {
    throw "Android NDK toolchain not found at $ToolchainBin"
}

Write-Host "[1/4] Ensuring Android Rust targets are installed..."
rustup target add aarch64-linux-android x86_64-linux-android

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = Join-Path $ToolchainBin "aarch64-linux-android26-clang.cmd"
$env:CC_aarch64_linux_android = Join-Path $ToolchainBin "aarch64-linux-android26-clang.cmd"
$env:AR_aarch64_linux_android = Join-Path $ToolchainBin "llvm-ar.exe"

$env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = Join-Path $ToolchainBin "x86_64-linux-android26-clang.cmd"
$env:CC_x86_64_linux_android = Join-Path $ToolchainBin "x86_64-linux-android26-clang.cmd"
$env:AR_x86_64_linux_android = Join-Path $ToolchainBin "llvm-ar.exe"

Push-Location $RustDir
try {
    Write-Host "[2/4] Building librusttune_core.so for arm64-v8a (aarch64-linux-android)..."
    cargo build --release --lib --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { throw "arm64 build failed" }

    Write-Host "[3/4] Building librusttune_core.so for x86_64 (x86_64-linux-android)..."
    cargo build --release --lib --target x86_64-linux-android
    if ($LASTEXITCODE -ne 0) { throw "x86_64 build failed" }

    $Arm64Out = Join-Path $JniLibs "arm64-v8a"
    $X64Out = Join-Path $JniLibs "x86_64"
    New-Item -ItemType Directory -Force -Path $Arm64Out, $X64Out, $KotlinOut | Out-Null

    Copy-Item -Force "target\aarch64-linux-android\release\librusttune_core.so" (Join-Path $Arm64Out "librusttune_core.so")
    Copy-Item -Force "target\x86_64-linux-android\release\librusttune_core.so" (Join-Path $X64Out "librusttune_core.so")

    Write-Host "[4/4] Generating UniFFI Kotlin bindings..."
    cargo build --lib
    if ($LASTEXITCODE -ne 0) { throw "host lib build failed" }
    cargo run --bin uniffi-bindgen -- generate --library "target\debug\rusttune_core.dll" --language kotlin --out-dir $KotlinOut
    if ($LASTEXITCODE -ne 0) { throw "uniffi-bindgen failed" }

    Write-Host "SUCCESS: Native libraries and Kotlin bindings generated!"
} finally {
    Pop-Location
}
