[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$')][string]$Name,
    [Parameter(Mandatory)][uri]$Room,
    [string]$PythonPath = 'python',
    [string]$HermesPath = 'hermes'
)

$ErrorActionPreference = 'Stop'
if ($Room.Scheme -notin @('ws', 'wss') -or $Room.AbsolutePath -ne '/ws') {
    throw 'Room must be a ws:// or wss:// URL ending in /ws.'
}
$python = (Get-Command $PythonPath -CommandType Application -ErrorAction Stop).Source
$hermes = (Get-Command $HermesPath -CommandType Application -ErrorAction Stop).Source
$root = Join-Path $env:LOCALAPPDATA 'HermesMesh'
$taskName = 'Hermes Mesh Bridge'
New-Item -ItemType Directory -Force -Path $root | Out-Null

$available = & $python -c 'import importlib.util,sys; print(sys.version_info >= (3,11) and importlib.util.find_spec(''websockets'') is not None)'
if ($available -ne 'True') {
    & $python -m venv (Join-Path $root 'venv')
    if ($LASTEXITCODE -ne 0) { throw 'Could not create a Python environment for the bridge.' }
    $python = Join-Path $root 'venv\Scripts\python.exe'
    & $python -m pip install 'websockets>=14,<17'
    if ($LASTEXITCODE -ne 0) { throw 'Could not install the bridge dependency.' }
}
$pythonw = Join-Path (Split-Path $python) 'pythonw.exe'
if (-not (Test-Path -LiteralPath $pythonw -PathType Leaf)) {
    throw 'The selected Python installation has no pythonw.exe.'
}

$task = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
if ($task -and $task.State -eq 'Running') { Stop-ScheduledTask -TaskName $taskName }
$bridge = Join-Path $root 'bridge.py'
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'bridge_181f97bf.py') -Destination $bridge -Force
$log = Join-Path $root 'bridge.log'

$user = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
$actionArgs = '"{0}" {1} --url "{2}" --log "{3}" --hermes-bin "{4}"' -f $bridge, $Name, $Room.AbsoluteUri, $log, $hermes
$action = New-ScheduledTaskAction -Execute $pythonw -Argument $actionArgs -WorkingDirectory $env:USERPROFILE
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
$principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
Register-ScheduledTask -TaskName $taskName -Description 'Connect this signed-in Hermes to the private Mesh room' -Action $action -Trigger $trigger -Principal $principal -Settings $settings -Force | Out-Null
Start-ScheduledTask -TaskName $taskName

$web = [UriBuilder]::new($Room)
$web.Scheme = if ($Room.Scheme -eq 'wss') { 'https' } else { 'http' }
$web.Port = $Room.Port
$web.Path = '/'
$web.Query = ''
$shortcut = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Hermes Mesh.url'
Set-Content -LiteralPath $shortcut -Value @('[InternetShortcut]', ('URL=' + $web.Uri.AbsoluteUri)) -Encoding ASCII
Write-Output "Started the Hermes Mesh bridge for $Name. Log: $log"
