$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'remote-frida-container.ps1')

$revision = '0123456789abcdef0123456789abcdef01234567'
$environment = @('JUDGE_BACKEND=onnx', 'JUDGE_THREADS=4')

if ((Get-RemoteFridaContainerAction -ContainerExists $false -Owned $false `
        -CurrentRevision '' -ExpectedRevision $revision -CurrentThreadLabel '' `
        -ContainerEnvironment @()) -ne 'Create') {
    throw 'Первый запуск должен создавать FRIDA-контейнер.'
}
if ((Get-RemoteFridaContainerAction -ContainerExists $true -Owned $true `
        -CurrentRevision $revision -ExpectedRevision $revision -CurrentThreadLabel '4' `
        -ContainerEnvironment $environment) -ne 'Reuse') {
    throw 'Повторный запуск должен использовать контейнер с тем же SHA и четырьмя потоками.'
}
if ((Get-RemoteFridaContainerAction -ContainerExists $true -Owned $true `
        -CurrentRevision 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' -ExpectedRevision $revision `
        -CurrentThreadLabel '4' -ContainerEnvironment $environment) -ne 'Replace') {
    throw 'Контейнер старой ревизии должен обновляться.'
}
if ((Get-RemoteFridaContainerAction -ContainerExists $true -Owned $true `
        -CurrentRevision $revision -ExpectedRevision $revision -CurrentThreadLabel '12' `
        -ContainerEnvironment @('JUDGE_BACKEND=onnx', 'JUDGE_THREADS=12')) -ne 'Replace') {
    throw 'Контейнер с другим числом потоков должен обновляться.'
}
if ((Get-RemoteFridaContainerAction -ContainerExists $true -Owned $false `
        -CurrentRevision '' -ExpectedRevision $revision -CurrentThreadLabel '' `
        -ContainerEnvironment @()) -ne 'Reject') {
    throw 'Чужой контейнер нельзя пересоздавать.'
}

$arguments = New-RemoteFridaContainerArguments -ContainerName 'stt-platform-remote-frida' `
    -ImageName 'stt-platform-remote-frida:onnx' -Revision $revision -Threads 4
foreach ($required in @(
        'JUDGE_THREADS=4',
        'stt-remote-frida-models:/models',
        "org.stt-platform.revision=$revision",
        'org.stt-platform.threads=4'
    )) {
    if ($arguments -notcontains $required) { throw "В параметрах контейнера отсутствует '$required'." }
}

$tokens = $null
$parseErrors = $null
[System.Management.Automation.Language.Parser]::ParseFile(
    (Join-Path $PSScriptRoot 'start-remote-frida.ps1'), [ref]$tokens, [ref]$parseErrors) | Out-Null
if ($parseErrors.Count -gt 0) { throw "Ошибка синтаксиса start-remote-frida.ps1: $($parseErrors[0].Message)" }

Write-Host 'Проверка настройки и обновления FRIDA пройдена.'
