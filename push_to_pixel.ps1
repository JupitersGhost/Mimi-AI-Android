param(
    [ValidateSet("debug", "release")]
    [string]$Variant = "debug",
    [string]$GgufPath = ""
)

$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apkPrimary = if ($Variant -eq "release") { "app\build\outputs\apk\release\app-release.apk" } else { "app\build\outputs\apk\debug\app-debug.apk" }
if (-not (Test-Path $apkPrimary)) {
    $apkPrimary = (Resolve-Path "app\build\outputs\apk\$Variant\app-$Variant.apk").Path
}
$ggufCache = $GgufPath
if ([string]::IsNullOrWhiteSpace($ggufCache)) {
    $candidates = @(
        "models\Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
        "$env:USERPROFILE\Downloads\Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
        "models\Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
        "models\Qwen3-4B-Instruct-2507-Q4_K_M.gguf"
    )
    $ggufCache = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
}

# 1. Fast ADB deployment for all authorized Android devices (Pixel 11 Pro XL & Galaxy S25 Ultra)
if (Test-Path $adb) {
    $adbLines = & $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\s+device$" }
    foreach ($line in $adbLines) {
        $serial = ($line -split "\s+")[0]
        Write-Output "============================================================"
        Write-Output "ADB Device Detected: $serial — Upgrading Mimi-AI ($Variant) in-place (preserving SQLCipher DB & PQC keys)..."
        & $adb -s $serial install -r $apkPrimary
        & $adb -s $serial push $apkPrimary "/sdcard/Download/$(Split-Path $apkPrimary -Leaf)"

        if ($ggufCache -and (Test-Path $ggufCache)) {
            & $adb -s $serial shell "mkdir -p /sdcard/Android/data/com.chirasu.mimiai/files/models"
            $alreadyThere = & $adb -s $serial shell "ls /sdcard/Android/data/com.chirasu.mimiai/files/models/Qwen3-4B-Instruct-2507-Q4_K_M.gguf 2>/dev/null"
            if (-not $alreadyThere) {
                Write-Output "Pushing Qwen3-4B-Instruct-2507-Q4_K_M.gguf (2.5 GB) to $serial..."
                & $adb -s $serial push $ggufCache "/sdcard/Android/data/com.chirasu.mimiai/files/models/Qwen3-4B-Instruct-2507-Q4_K_M.gguf"
            } else {
                Write-Output "Qwen3-4B-Instruct-2507-Q4_K_M.gguf already present on $serial."
            }
        }

        & $adb -s $serial shell am start -n com.chirasu.mimiai/.MainActivity
    }
}

# 2. MTP Shell COM fallback for phones without USB debugging enabled
Write-Output "Checking MTP Shell COM devices..."
$shell = New-Object -ComObject Shell.Application
$phones = @($shell.NameSpace(17).Items() | Where-Object {
    $_.Name -match "Pixel|jupitervoid|Galaxy|S25|SM-S93" -or
    $_.Type -match "Mobile Phone" -or
    $_.Path -match "vid_04e8|vid_18d1"
})

foreach ($device in $phones) {
    Write-Output "Found MTP device: $($device.Name) [$($device.Type)]"
    $storage = $device.GetFolder.Items() | Where-Object { $_.Name -match "Internal" } | Select-Object -First 1
    if (-not $storage) { continue }
    $downloadItem = $storage.GetFolder.Items() | Where-Object { $_.Name -match "^Download$|^Downloads$" } | Select-Object -First 1
    if (-not $downloadItem) { continue }
    $downloadFolder = $downloadItem.GetFolder

    $fileName = [System.IO.Path]::GetFileName($apkPrimary)
    $exists = $downloadFolder.Items() | Where-Object { $_.Name -eq $fileName }
    if (-not $exists) {
        Write-Output "Transferring $fileName via MTP to $($device.Name)..."
        $downloadFolder.CopyHere($apkPrimary, 20)
        for ($w = 0; $w -lt 30; $w++) {
            Start-Sleep -Seconds 1
            if ($downloadFolder.Items() | Where-Object { $_.Name -eq $fileName }) { break }
        }
    }
}
