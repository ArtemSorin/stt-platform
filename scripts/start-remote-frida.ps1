# Запускается на отдельном Windows-ноутбуке из PowerShell от администратора.
$ErrorActionPreference = 'Stop'
$containerName = 'stt-platform-remote-frida'
$imageName = 'stt-platform-remote-frida:onnx'
$firewallRuleName = 'STT Platform Remote FRIDA 9100'
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Запустите PowerShell от имени администратора: нужен доступ для правила брандмауэра частной сети.'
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
    $owned = docker ps -a --filter "name=^/${containerName}$" --filter 'label=org.stt-platform.role=remote-frida' --format '{{.Names}}'
    if ($LASTEXITCODE -ne 0 -or $owned -ne $containerName) { throw "Контейнер $containerName уже существует и не принадлежит этому сценарию." }
    docker start $containerName | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить существующий контейнер FRIDA.' }
} else {
    Write-Host 'Первый запуск: собираем FRIDA. Скачивание зависимостей и модели может занять несколько минут.'
    docker build -f analytics-service/judge/Dockerfile -t $imageName 'https://github.com/ArtemSorin/stt-platform.git#refactor/add-fisrt-containerization'
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось собрать FRIDA. Проверьте подключение к GitHub и повторите команду.' }
    docker run -d --name $containerName --label 'org.stt-platform.role=remote-frida' --restart unless-stopped -p 9100:9100 -v stt-remote-frida-models:/models $imageName | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить FRIDA. Проверьте, свободен ли порт 9100.' }
}
if (-not (Get-NetFirewallRule -DisplayName $firewallRuleName -ErrorAction SilentlyContinue)) {
    New-NetFirewallRule -DisplayName $firewallRuleName -Direction Inbound -Action Allow -Protocol TCP -LocalPort 9100 -RemoteAddress LocalSubnet -Profile Private | Out-Null
}
Write-Host 'Ожидаем загрузку и прогрев модели FRIDA (при первом запуске скачиваются веса)...'
$deadline = (Get-Date).AddMinutes(25)
$ready = $false
while ((Get-Date) -lt $deadline) {
    try {
        $status = Invoke-RestMethod -Uri 'http://127.0.0.1:9100/status' -TimeoutSec 3
        if ($status.backend -like 'onnx*' -or $status.backend -like 'torch*') { $ready = $true; break }
    } catch { }
    $state = docker inspect --format '{{.State.Status}}' $containerName
    if ($state -ne 'running') { docker logs --tail 50 $containerName; throw 'Контейнер FRIDA остановился.' }
    Start-Sleep -Seconds 5
}
if (-not $ready) { docker logs --tail 50 $containerName; throw 'FRIDA не стала готова за 25 минут. Повторите команду и проверьте логи.' }
Write-Host "FRIDA готова: backend=$($status.backend), модель=$($status.model)."
Write-Host 'IPv4-адреса активных сетевых адаптеров (выберите адрес Wi-Fi):'
Get-NetIPConfiguration | Where-Object { $_.NetAdapter.Status -eq 'Up' -and $_.IPv4Address } |
    ForEach-Object { Write-Host ("  {0}: {1}" -f $_.InterfaceAlias, (($_.IPv4Address.IPAddress) -join ', ')) }
Write-Host 'Передайте адрес Wi-Fi на основной ноутбук. Логи: docker logs -f stt-platform-remote-frida'
