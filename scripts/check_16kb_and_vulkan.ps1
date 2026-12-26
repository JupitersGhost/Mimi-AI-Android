<#
.SYNOPSIS
Verifies Android 15/16 16 KB ELF LOAD segment alignment across all arm64-v8a native libraries
and checks whether libggml-vulkan.so is installed for Pixel Tensor GPU offload.
#>
param(
    [string]$JniDir = "app\src\main\jniLibs\arm64-v8a"
)

if (-not (Test-Path $JniDir)) {
    Write-Error "Directory not found: $JniDir"
    exit 1
}

$libs = Get-ChildItem -Path $JniDir -Filter "*.so" | Sort-Object Name
Write-Output "Scanning $($libs.Count) native libraries in $JniDir..."

# Locate llvm-readelf from Android NDK if present
$readelf = Get-ChildItem -Path "$env:LOCALAPPDATA\Android\Sdk\ndk" -Filter "llvm-readelf.exe" -Recurse -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty FullName

$vulkanPresent = $false
foreach ($lib in $libs) {
    if ($lib.Name -eq "libggml-vulkan.so") { $vulkanPresent = $true }
    if ($readelf) {
        $out = & $readelf -lW $lib.FullName 2>$null | Select-String "^\s*LOAD\s+"
        $badAlign = $false
        foreach ($line in $out) {
            if ($line.Line -notmatch "0x4000\s*$" -and $line.Line -notmatch "0x10000\s*$") {
                $badAlign = $true
            }
        }
        $tag = if ($badAlign) { "[WARN: <16KB align]" } else { "[OK: 16KB aligned]" }
        Write-Output ("  {0,-32} {1,9:N0} B   {2}" -f $lib.Name, $lib.Length, $tag)
    } else {
        Write-Output ("  {0,-32} {1,9:N0} B   (install NDK llvm-readelf to check 16KB alignment)" -f $lib.Name, $lib.Length)
    }
}

Write-Output ""
if ($vulkanPresent) {
    Write-Output "[OK] libggml-vulkan.so is present! Pixel 11 Pro XL will automatically offload GGUF layers to Vulkan0 GPU."
} else {
    Write-Output "[INFO] libggml-vulkan.so is not yet bundled in $JniDir."
    Write-Output "       LocalGgufManager already supports Vulkan0 auto-detection — build llama.cpp for Android arm64-v8a with"
    Write-Output "       -DGGML_VULKAN=ON -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384 and drop libggml-vulkan.so here."
}
