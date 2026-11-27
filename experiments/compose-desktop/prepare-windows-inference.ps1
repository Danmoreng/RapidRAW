[CmdletBinding()]
param(
    [string]$Destination = (Join-Path $PSScriptRoot 'build/windows-inference')
)

$ErrorActionPreference = 'Stop'
$runtime = New-Item -ItemType Directory -Force -Path $Destination
$downloads = New-Item -ItemType Directory -Force -Path (Join-Path $runtime.FullName 'packages')
$packages = @(
    @{
        Id = 'microsoft.ml.onnxruntime'
        Version = '1.32.0'
        Sha256 = 'A9150BC2992CBBB6722070DA9910E1FFA989A8BFC67BDD5BB8E745CA755641DB'
        Files = @{
            'runtimes/win-x64/native/onnxruntime.dll' = 'onnxruntime.dll'
            'runtimes/win-x64/native/onnxruntime_providers_shared.dll' = 'onnxruntime_providers_shared.dll'
            'LICENSE' = 'ONNX-RUNTIME-LICENSE.txt'
            'ThirdPartyNotices.txt' = 'ONNX-RUNTIME-THIRD-PARTY-NOTICES.txt'
        }
    }
    @{
        Id = 'microsoft.ml.onnxruntime.ep.webgpu'
        Version = '0.6.0'
        Sha256 = 'EC1123D85EDFF3DD4AA6ED40ADCF55DF6D69C60319F4430732D930E3DB5F83E7'
        Files = @{
            'runtimes/win-x64/native/onnxruntime_providers_webgpu.dll' = 'onnxruntime_providers_webgpu.dll'
            'runtimes/win-x64/native/dxcompiler.dll' = 'dxcompiler.dll'
            'runtimes/win-x64/native/D3D12/D3D12Core.dll' = 'D3D12/D3D12Core.dll'
            'runtimes/win-x64/native/D3D12/d3d12SDKLayers.dll' = 'D3D12/d3d12SDKLayers.dll'
            'LICENSE' = 'WEBGPU-LICENSE.txt'
            'ThirdPartyNotices.txt' = 'WEBGPU-THIRD-PARTY-NOTICES.txt'
        }
    }
)

Add-Type -AssemblyName System.IO.Compression.FileSystem
foreach ($package in $packages) {
    $name = "$($package.Id).$($package.Version).nupkg"
    $archivePath = Join-Path $downloads.FullName $name
    if (-not (Test-Path -LiteralPath $archivePath -PathType Leaf) -or
        (Get-FileHash -LiteralPath $archivePath).Hash -ne $package.Sha256) {
        $temporary = "$archivePath.download"
        try {
            $url = "https://api.nuget.org/v3-flatcontainer/$($package.Id)/$($package.Version)/$name"
            Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $temporary
            if ((Get-FileHash -LiteralPath $temporary).Hash -ne $package.Sha256) {
                throw "Checksum mismatch for $name."
            }
            Move-Item -LiteralPath $temporary -Destination $archivePath -Force
        } finally {
            if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
        }
    }
}

New-Item -ItemType Directory -Force -Path (Join-Path $runtime.FullName 'D3D12') | Out-Null
foreach ($package in $packages) {
    $archivePath = Join-Path $downloads.FullName "$($package.Id).$($package.Version).nupkg"
    $archive = [IO.Compression.ZipFile]::OpenRead($archivePath)
    try {
        foreach ($file in $package.Files.GetEnumerator()) {
            $entry = $archive.GetEntry($file.Key)
            if ($null -eq $entry) { throw "Missing $($file.Key) in $archivePath." }
            $path = Join-Path $runtime.FullName $file.Value
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $path, $true)
        }
    } finally {
        $archive.Dispose()
    }
}

$runtime.FullName
