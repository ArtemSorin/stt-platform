# Выбирает повторное использование, обновление или отказ, не трогая чужой контейнер.
function Get-RemoteFridaContainerAction {
    param(
        [bool]$ContainerExists,
        [bool]$Owned,
        [string]$CurrentRevision,
        [string]$ExpectedRevision,
        [string]$CurrentThreadLabel,
        [string[]]$ContainerEnvironment,
        [int]$ExpectedThreads = 4
    )

    if (-not $ContainerExists) { return 'Create' }
    if (-not $Owned) { return 'Reject' }

    $threadSettings = @($ContainerEnvironment | Where-Object { $_ -like 'JUDGE_THREADS=*' })
    $backendSettings = @($ContainerEnvironment | Where-Object { $_ -like 'JUDGE_BACKEND=*' })
    $expectedThreadValue = "JUDGE_THREADS=$ExpectedThreads"
    $backendIsOnnx = $backendSettings.Count -eq 1 -and $backendSettings[0] -eq 'JUDGE_BACKEND=onnx'
    $threadsMatch = $threadSettings.Count -eq 1 -and $threadSettings[0] -eq $expectedThreadValue

    if ($CurrentRevision -ne $ExpectedRevision -or $CurrentThreadLabel -ne "$ExpectedThreads" -or -not $threadsMatch -or -not $backendIsOnnx) {
        return 'Replace'
    }
    return 'Reuse'
}

# Собирает параметры контейнера, оставляя модель в отдельном именованном томе.
function New-RemoteFridaContainerArguments {
    param(
        [string]$ContainerName,
        [string]$ImageName,
        [string]$Revision,
        [int]$Threads = 4
    )

    return @(
        '--name', $ContainerName,
        '--label', 'org.stt-platform.role=remote-frida',
        '--label', "org.stt-platform.revision=$Revision",
        '--label', "org.stt-platform.threads=$Threads",
        '--restart', 'unless-stopped',
        '-p', '9100:9100',
        '--env', "JUDGE_THREADS=$Threads",
        '-v', 'stt-remote-frida-models:/models',
        $ImageName
    )
}
