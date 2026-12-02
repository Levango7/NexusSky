# M9 编排引擎机队执行端口 E2E（2026-12-02，PR3b-3 证据）
#
# 断言目标（真实链路：引擎 phase2 → 审批队列 → dispatcher → drone-sim 真收 DO_REPOSITION）：
#   B1  双 drone-sim（sysid=1/2）上线、arm、takeoff 后在空中（仅空中机门槛）
#   B2  POST /emergency/orch/start → 引擎阶段 2（组网部署）COMPLETED
#   B3  阶段 2 的部署请求逐机进入审批队列（action=FLEET_REPOSITION，params 含
#       lat/lon/alt + missionRef=orch-plan:<id>）
#   B4  **批准前** 两台 sim 都没收到 DO_REPOSITION（引擎不直接驱动飞机）
#   B5  逐机批准 → dispatcher 异步执行 → executed=true
#   B6  sim 日志出现 DO_REPOSITION 且经纬度与申请单一致（真实 MAVLink 往返）
#   B7  重复批准 → 409（一次性授权）
#   B8  后端日志出现 "fleet payload (record-only)"（cell/relay/txPower 仅记录）
#
# 口径：自研模拟器 + 云端引擎/审批/分发 = **T2**；不是 PX4/ArduPilot SITL，不是 T1 真机。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-orch-fleet-deploy.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-orch-fleet-deploy.ps1 -SkipBuild
#
# 前置：JDK 17 + Maven（缺少 jar 时自动构建）

param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$Root = Resolve-Path (Join-Path $PSScriptRoot '..')
. (Join-Path $PSScriptRoot 'e2e-common.ps1')
$TempDir = Get-E2eTempDir
$Fail = 0
$script:CleanupActions = @()
$Marker = 'e2e-orch-fleet-deploy'

# ---- 端口/实体（避开 8080/18103/18105-18106/14546-14552 常驻与其它 e2e）----
$BackendPort = if ($env:AF_BACKEND_PORT) { [int]$env:AF_BACKEND_PORT } else { 18107 }
$Sim1Port = if ($env:AF_SIM1_PORT) { [int]$env:AF_SIM1_PORT } else { 14553 }
$Sim2Port = if ($env:AF_SIM2_PORT) { [int]$env:AF_SIM2_PORT } else { 14554 }
$Sysid1 = 1
$Sysid2 = 2
$AdminUser = 'admin'
$AdminPass = 'orch-fleet-e2e-0123'
$Base = "http://localhost:$BackendPort/api/v1"

function Assert-True($cond, $msg) {
    if ($cond) {
        Write-Host "  [PASS] $msg" -ForegroundColor Green
    } else {
        Write-Host "  [FAIL] $msg" -ForegroundColor Red
        $script:Fail++
    }
}

function Stop-Proc($p) {
    if ($p -and -not $p.HasExited) {
        $procId = $p.Id
        $script:CleanupActions += [scriptblock]::Create(
            "try { Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue } catch {}")
    }
}

function Wait-Until([scriptblock]$probe, [int]$timeoutSec, [int]$intervalMs = 500) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        try {
            if (& $probe) { return $true }
        } catch { }
        Start-Sleep -Milliseconds $intervalMs
    }
    return $false
}

function Read-SimLog($stdoutPath, $stderrPath) {
    $text = ''
    foreach ($f in @($stdoutPath, $stderrPath)) {
        if (Test-Path $f) { $text += (Get-Content -Raw -Path $f) }
    }
    return $text
}

try {
    $stale = Stop-E2eStaleProcesses -Marker $Marker
    if ($stale -gt 0) { Write-Host "  清理残留进程 $stale 个" -ForegroundColor Yellow }

    foreach ($port in @($BackendPort, $Sim1Port, $Sim2Port)) {
        $udp = Get-NetUDPEndpoint -LocalPort $port -ErrorAction SilentlyContinue
        $tcp = Get-NetTCPConnection -LocalPort $port -ErrorAction SilentlyContinue
        if ($udp -or $tcp) {
            Write-Host "  [FAIL] 端口 $port 已被占用（UDP/TCP 监听）" -ForegroundColor Red
            $Fail++
            throw "port busy: $port"
        }
    }

    $backendJar = Get-E2eJar -Root $Root -Module 'cloud-backend' -Jar 'aerofleet-cloud-backend-0.1.0-SNAPSHOT.jar'
    $simJar = Get-E2eJar -Root $Root -Module 'drone-sim' -Jar 'aerofleet-drone-sim-0.1.0-SNAPSHOT-shaded.jar'
    if (-not $SkipBuild -or -not (Test-Path $backendJar) -or -not (Test-Path $simJar)) {
        Write-Host '[1/8] 构建后端 + 模拟器...'
        if (Test-Path 'E:\dev-tools\jdk17.0.20_8') {
            $env:JAVA_HOME = 'E:\dev-tools\jdk17.0.20_8'
            $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
        }
        Push-Location $Root
        mvn -q package -DskipTests
        Pop-Location
    } else {
        Write-Host '[1/8] 使用既有 jar（-SkipBuild）'
    }

    $java = Get-E2eJava
    Assert-E2eJava17 -JavaExe $java

    # ---- 1. 起服务：双 sim + 引擎开启/审批开启的云端 ----
    Write-Host '[2/8] 启动 2 台 drone-sim + cloud-backend（engine-enabled + require-approval）...'
    $sim1Log = Join-Path $TempDir 'af-pr3b3-sim1.log'
    $sim1Err = Join-Path $TempDir 'af-pr3b3-sim1.err'
    $sim1 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $simJar, '--port', "$Sim1Port", '--sysid', "$Sysid1",
        '--name', 'AF-PR3B3-01'
    ) -PassThru -RedirectStandardOutput $sim1Log -RedirectStandardError $sim1Err
    Stop-Proc $sim1

    $sim2Log = Join-Path $TempDir 'af-pr3b3-sim2.log'
    $sim2Err = Join-Path $TempDir 'af-pr3b3-sim2.err'
    $sim2 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $simJar, '--port', "$Sim2Port", '--sysid', "$Sysid2",
        '--name', 'AF-PR3B3-02'
    ) -PassThru -RedirectStandardOutput $sim2Log -RedirectStandardError $sim2Err
    Stop-Proc $sim2

    $backendLog = Join-Path $TempDir 'af-pr3b3-backend.log'
    $backend = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $backendJar, "--server.port=$BackendPort",
        '--spring.profiles.active=dev',
        '--spring.datasource.url=jdbc:h2:mem:orch-fleet-e2e;DB_CLOSE_DELAY=-1',
        '--aerofleet.security.jwt-secret=e2e-orch-fleet-secret-0123456789abcdef',
        "--aerofleet.security.bootstrap-admin-username=$AdminUser",
        "--aerofleet.security.bootstrap-admin-password=$AdminPass",
        "--aerofleet.drone-port=$Sim1Port",
        "--aerofleet.drone-extra-ports=$Sim2Port",
        '--aerofleet.emergency.orch.engine-enabled=true',
        '--aerofleet.auto-command.require-approval=true'
    ) -PassThru -RedirectStandardOutput $backendLog
    Stop-Proc $backend

    # ---- 2. 双机上线 ----
    Write-Host '[3/8] 等待双机上线（dev profile 启动约 30-60s）...'
    $online = Wait-Until {
        $drones = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2
        $has1 = @($drones | Where-Object { $_.sysid -eq $Sysid1 -and $_.online }).Count -gt 0
        $has2 = @($drones | Where-Object { $_.sysid -eq $Sysid2 -and $_.online }).Count -gt 0
        return ($has1 -and $has2)
    } 150
    Assert-True $online '双机上线（sysid=1/2）'
    if (-not $online) { throw 'sims never came online' }

    $login = Invoke-RestMethod -Method Post -Uri "$Base/auth/login" `
        -Body (@{ username = $AdminUser; password = $AdminPass } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -TimeoutSec 10
    $token = $login.token
    Assert-True (-not [string]::IsNullOrEmpty($token)) '登录返回非空 JWT'
    $headers = @{ Authorization = "Bearer $token" }

    # ---- 3. arm + takeoff（引擎执行端口只接受空中机）----
    Write-Host '[4/8] 双机 arm + takeoff...'
    foreach ($sysid in @($Sysid1, $Sysid2)) {
        Invoke-RestMethod -Method Post -Uri "$Base/drones/$sysid/commands" `
            -Body (@{ type = 'arm' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
    }
    $armed = Wait-Until {
        $d = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2
        $a1 = @($d | Where-Object { $_.sysid -eq $Sysid1 -and $_.armed }).Count -gt 0
        $a2 = @($d | Where-Object { $_.sysid -eq $Sysid2 -and $_.armed }).Count -gt 0
        return ($a1 -and $a2)
    } 30
    Assert-True $armed '双机 armed'

    foreach ($sysid in @($Sysid1, $Sysid2)) {
        Invoke-RestMethod -Method Post -Uri "$Base/drones/$sysid/commands" `
            -Body (@{ type = 'takeoff'; alt = 30 } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
    }
    $airborne = Wait-Until {
        $d = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2
        $ok = $true
        foreach ($sysid in @($Sysid1, $Sysid2)) {
            $row = @($d | Where-Object { $_.sysid -eq $sysid })[0]
            if (-not $row -or $null -eq $row.relativeAlt -or $row.relativeAlt -le 5) { $ok = $false }
        }
        return $ok
    } 45
    Assert-True $airborne '双机空中（relativeAlt>5）'

    # ---- 4. 启动编排计划（场景=3 自定义）----
    Write-Host '[5/8] 启动应急编排（触发引擎 phase2 部署请求）...'
    $body = @{
        scenarioType = 3
        centerLat    = 450000000
        centerLon    = -730000000
        radius       = 2000
        droneIds     = @($Sysid1, $Sysid2)
    } | ConvertTo-Json
    $started = Invoke-RestMethod -Method Post -Uri "$Base/emergency/orch/start" `
        -Body $body -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
    $planId = $started.planId
    Assert-True ($planId -gt 0) "planId 返回（$planId）"
    if (-not ($planId -gt 0)) { throw 'no planId' }

    $phase2Done = Wait-Until {
        $plan = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId" -Headers $headers -TimeoutSec 3
        return ($plan.phases[2].status -eq 'COMPLETED')
    } 60
    Assert-True $phase2Done '引擎阶段 2（组网部署）COMPLETED'

    # ---- 5. 部署请求进入审批队列（批准前零命令）----
    Write-Host '[6/8] 等待 FLEET_REPOSITION 申请单...'
    $pendingList = @()
    $gotPending = Wait-Until {
        $resp = Invoke-RestMethod -Uri "$Base/approvals?status=PENDING" `
            -Headers $headers -TimeoutSec 3
        $script:pendingList = @($resp.approvals | Where-Object {
            $_.action -eq 'FLEET_REPOSITION'
        })
        return $script:pendingList.Count -ge 1
    } 60
    $pendingList = $script:pendingList
    Assert-True $gotPending "phase2 部署请求进入审批队列（PENDING=$($pendingList.Count)）"
    if (-not $gotPending) { throw 'no fleet approvals' }

    $paramsOk = $true
    foreach ($a in $pendingList) {
        if ($null -eq $a.params.lat -or $null -eq $a.params.lon -or $null -eq $a.params.alt) { $paramsOk = $false }
        if (-not ("$($a.params.missionRef)" -like "orch-plan:*")) { $paramsOk = $false }
        if ($a.executed -ne $false) { $paramsOk = $false }
    }
    Assert-True $paramsOk '申请单 params 含目标坐标 + missionRef，且 executed=false'

    Start-Sleep -Milliseconds 800
    $sim1Text = Read-SimLog $sim1Log $sim1Err
    $sim2Text = Read-SimLog $sim2Log $sim2Err
    Assert-True (-not ($sim1Text -match 'DO_REPOSITION')) '批准前 sim1 未收到 DO_REPOSITION'
    Assert-True (-not ($sim2Text -match 'DO_REPOSITION')) '批准前 sim2 未收到 DO_REPOSITION'

    # ---- 6. 逐机批准 → dispatcher 执行 → sim 真收命令 ----
    Write-Host '[7/8] 逐机批准并等待 dispatcher 执行...'
    $approvedIds = @()
    foreach ($a in $pendingList) {
        $res = Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($a.id)/approve" `
            -Body (@{ reason = 'e2e: fleet deploy approved' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
        if ($res.status -eq 'APPROVED') { $approvedIds += $a.id }
    }
    Assert-True ($approvedIds.Count -eq $pendingList.Count) `
        "全部申请单批准成功（$($approvedIds.Count)/$($pendingList.Count)）"

    $allExecuted = $true
    foreach ($a in $pendingList) {
        $oneExecuted = Wait-Until {
            $view = Invoke-RestMethod -Uri "$Base/approvals/$($a.id)" `
                -Headers $headers -TimeoutSec 3
            return ($view.executed -eq $true -and [string]::IsNullOrEmpty($view.executionError))
        } 20
        if (-not $oneExecuted) { $allExecuted = $false }
    }
    Assert-True $allExecuted '全部申请单 executed=true 且无执行错误'

    $allCommandsSeen = $true
    foreach ($a in $pendingList) {
        $simText = if ($a.sysid -eq $Sysid1) { Read-SimLog $sim1Log $sim1Err }
                   else { Read-SimLog $sim2Log $sim2Err }
        $pattern = 'DO_REPOSITION: fly to lat=([-0-9.E]+) lon=([-0-9.E]+) alt='
        $m = [regex]::Match($simText, $pattern)
        if (-not $m.Success) {
            $allCommandsSeen = $false
            continue
        }
        $simLat = [double]::Parse($m.Groups[1].Value, [Globalization.CultureInfo]::InvariantCulture)
        $simLon = [double]::Parse($m.Groups[2].Value, [Globalization.CultureInfo]::InvariantCulture)
        if ([math]::Abs($simLat - [double]$a.params.lat) -gt 1e-5) { $allCommandsSeen = $false }
        if ([math]::Abs($simLon - [double]$a.params.lon) -gt 1e-5) { $allCommandsSeen = $false }
    }
    Assert-True $allCommandsSeen '对应 sim 收到 DO_REPOSITION 且经纬度与申请单一致'

    # ---- 7. 重放 409 + 载荷仅记录 ----
    $replayStatus = 0
    try {
        Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($pendingList[0].id)/approve" `
            -Body (@{ reason = 'replay' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
        $replayStatus = 200
    } catch {
        if ($_.Exception.Response) { $replayStatus = [int]$_.Exception.Response.StatusCode } else { $replayStatus = -1 }
    }
    Assert-True ($replayStatus -eq 409) "重复批准被拒（HTTP $replayStatus，期望 409）"

    $backendText = if (Test-Path $backendLog) { Get-Content -Raw -Path $backendLog } else { '' }
    Assert-True ($backendText -match 'fleet payload \(record-only\)') `
        '载荷配置仅记录（cell/relay/txPower 无飞控命令）'

} catch {
    Write-Host "  [FAIL] 异常：$($_.Exception.Message)" -ForegroundColor Red
    $Fail++
} finally {
    foreach ($a in $script:CleanupActions) { & $a }
    Start-Sleep -Milliseconds 300
    $left = Stop-E2eStaleProcesses -Marker $Marker
    if ($left -gt 0) { Write-Host "  清理残留进程 $left 个" -ForegroundColor Yellow }
}

Write-Host ''
if ($Fail -eq 0) {
    Write-Host '=== e2e-orch-fleet-deploy: ALL PASS ===' -ForegroundColor Green
    exit 0
} else {
    Write-Host "=== e2e-orch-fleet-deploy: $Fail FAILED ===" -ForegroundColor Red
    exit 1
}
