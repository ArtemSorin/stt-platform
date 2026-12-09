# Запускается на втором Windows-ноутбуке из чистого checkout нужной ветки.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'remote-frida-container.ps1')

$containerName = 'stt-platform-remote-frida'
$imageName = 'stt-platform-remote-frida:onnx'
$firewallRuleName = 'STT Platform Remote FRIDA 9100'
$threads = 4
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Push-Location $projectRoot

try {
    $branch = git -C $projectRoot rev-parse --abbrev-ref HEAD
    if ($LASTEXITCODE -ne 0 -or ($branch | Out-String).Trim() -ne 'refactor/report-at-the-end') {
        throw 'Откройте ветку refactor/report-at-the-end и повторите запуск.'
    }
    $sourceRevision = (git -C $projectRoot rev-parse HEAD | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $sourceRevision -notmatch '^[0-9a-f]{40}$') {
        throw 'Не удалось определить SHA исходников для FRIDA.'
    }
    $dirtyFiles = git -C $projectRoot status --porcelain
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось проверить состояние checkout.' }
    if ($dirtyFiles) { throw 'Перед запуском обновите ветку и закоммитьте или уберите незакоммиченные изменения.' }

    $principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw 'Запустите PowerShell от имени администратора: нужно правило брандмауэра частной сети.'
    }
    if (-not (Get-NetConnectionProfile | Where-Object { $_.NetworkCategory -eq 'Private' })) {
        throw 'Не найдена частная сеть Windows. Подключитесь к доверенному Wi-Fi и установите для него тип Частная сеть.'
    }

    docker info --format '{{.OSType}}' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Запустите Docker Desktop с Linux-контейнерами и повторите команду.' }
    $engineOs = docker info --format '{{.OSType}}'
    if (($engineOs | Out-String).Trim() -ne 'linux') { throw 'Нужны Linux-контейнеры Docker Desktop.' }

    $existing = docker ps -a --filter "name=^/${containerName}$" --format '{{.Names}}'
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать список контейнеров Docker.' }
    if ($existing -eq $containerName) {
        $labelsJson = docker inspect --format '{{json .Config.Labels}}' $containerName
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать метки существующего контейнера.' }
        $environmentJson = docker inspect --format '{{json .Config.Env}}' $containerName
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось прочитать настройки существующего контейнера.' }
        $labels = $labelsJson | ConvertFrom-Json
        $containerEnvironment = @($environmentJson | ConvertFrom-Json)
        $owned = $labels.'org.stt-platform.role' -eq 'remote-frida'
        $action = Get-RemoteFridaContainerAction -ContainerExists $true -Owned $owned `
            -CurrentRevision $labels.'org.stt-platform.revision' -ExpectedRevision $sourceRevision `
            -CurrentThreadLabel $labels.'org.stt-platform.threads' -ContainerEnvironment $containerEnvironment `
            -ExpectedThreads $threads
    }
    else {
        $action = 'Create'
    }

    if ($action -eq 'Reject') {
        throw "Контейнер $containerName уже существует и не принадлежит этому сценарию. Он оставлен без изменений."
    }
    if ($action -eq 'Replace') {
        Write-Host "Обновляем FRIDA с исходников $sourceRevision и настраиваем $threads потока. Том модели сохраняется."
    }
    elseif ($action -eq 'Create') {
        Write-Host "Первый запуск FRIDA из $sourceRevision. Сборка и загрузка модели могут занять время."
    }

    if ($action -in @('Create', 'Replace')) {
        docker build --label "org.stt-platform.revision=$sourceRevision" `
            -f analytics-service/judge/Dockerfile -t $imageName .
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось собрать FRIDA из текущей ветки. Проверьте Docker и подключение к GitHub.' }

        if ($action -eq 'Replace') {
            $state = docker inspect --format '{{.State.Status}}' $containerName
            if ($LASTEXITCODE -ne 0) { throw 'Не удалось проверить состояние прежней FRIDA.' }
            if ($state -eq 'running') {
                docker stop $containerName | Out-Null
                if ($LASTEXITCODE -ne 0) { throw 'Не удалось остановить прежний контейнер FRIDA.' }
            }
            docker rm $containerName | Out-Null
            if ($LASTEXITCODE -ne 0) { throw 'Не удалось убрать прежний контейнер FRIDA.' }
        }

        $runArguments = New-RemoteFridaContainerArguments -ContainerName $containerName `
            -ImageName $imageName -Revision $sourceRevision -Threads $threads
        docker run -d @runArguments | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить FRIDA. Проверьте, свободен ли порт 9100.' }
    }
    else {
        docker start $containerName | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить контейнер FRIDA.' }
    }

    if (-not (Get-NetFirewallRule -DisplayName $firewallRuleName -ErrorAction SilentlyContinue)) {
        New-NetFirewallRule -DisplayName $firewallRuleName -Direction Inbound -Action Allow `
            -Protocol TCP -LocalPort 9100 -RemoteAddress LocalSubnet -Profile Private | Out-Null
    }

    Write-Host 'Ожидаем загрузку и прогрев FRIDA (при первом запуске скачиваются веса)...'
    $deadline = (Get-Date).AddMinutes(25)
    $ready = $false
    while ((Get-Date) -lt $deadline) {
        try {
            $status = Invoke-RestMethod -Uri 'http://127.0.0.1:9100/status' -TimeoutSec 3
            if ($status.backend -like 'onnx*') { $ready = $true; break }
        } catch { }
        $state = docker inspect --format '{{.State.Status}}' $containerName
        if ($LASTEXITCODE -ne 0 -or $state -ne 'running') {
            docker logs --tail 50 $containerName
            throw 'Контейнер FRIDA остановился.'
        }
        Start-Sleep -Seconds 5
    }
    if (-not $ready) { docker logs --tail 50 $containerName; throw 'FRIDA не стала готова за 25 минут. Проверьте логи и повторите команду.' }

    $actualThreads = docker exec $containerName printenv JUDGE_THREADS
    if ($LASTEXITCODE -ne 0 -or ($actualThreads | Out-String).Trim() -ne "$threads") {
        throw "FRIDA запустилась с неожиданным числом потоков. Ожидалось: $threads."
    }
    Write-Host "FRIDA готова: backend=$($status.backend), модель=$($status.model), потоков=$threads, revision=$sourceRevision."
    Write-Host 'IPv4-адреса активных сетевых адаптеров (передайте основной ноутбук адрес Wi-Fi):'
    Get-NetIPConfiguration | Where-Object { $_.NetAdapter.Status -eq 'Up' -and $_.IPv4Address } |
        ForEach-Object { Write-Host ("  {0}: {1}" -f $_.InterfaceAlias, (($_.IPv4Address.IPAddress) -join ', ')) }
    Write-Host 'Логи: docker logs -f stt-platform-remote-frida'
}
finally {
    Pop-Location
}
