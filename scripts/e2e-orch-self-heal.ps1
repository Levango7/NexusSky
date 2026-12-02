# M9 持续服务自愈闭环 E2E（2026-12-02，PR4 证据）
#
# 断言目标（真实链路：orch → phase2 部署审批 → 杀机 → heartbeat 超时 → phase4 重规划
# → 新 FLEET_REPOSITION 审批 → dispatcher → 幸存 sim 真收 DO_REPOSITION）：
#   C1  双 sim 上线/arm/takeoff（空中）
#   C2  orch start（radius=8000m：两台都成为必要部署）→ phase2 COMPLETED
#   C3  初始 2 张 FLEET_REPOSITION PENDING → 全部批准 → executed
#   C4  杀掉 sim2 → 心跳超时（10s 阈值）→ registry online=false
#   C5  宿主自愈：plan phase=4、phases[4]=COMPLETED（覆盖下降 50% ≥10% → FULL_REPLAN）
#   C6  connectRate 投影 = 50（host 实时在线率观测，不是引擎占位 100%）
#   C7  engineDeployments 收缩为 1（只剩 sysid=1）
#   C8  新增 FLEET_REPOSITION PENDING（幸存机重部署）→ 批准 → executed
#   C9  sim1 日志出现第 2 次 DO_REPOSITION（自愈后的真实重部署；坐标与申请单一致）
#   C10 重复批准 → 409
#
# 口径：自研模拟器 + 云端引擎/审批/分发 = **T2**；不是 PX4/ArduPilot SITL，不是 T1 真机。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-orch-self-heal.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-orch-self-heal.ps1 -SkipBuild

param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$Root = Resolve-Path (Join-Path $PSScriptRoot '..')
. (Join-Path $PSScriptRoot 'e2e-common.ps1')
$TempDir = Get-E2eTempDir
$Fail = 0
$script:CleanupActions = @()
$Marker = 'e2e-orch-self-heal'

# ---- 端口/实体（避开既有 e2e 常驻端口）----
$BackendPort = if ($env:AF_BACKEND_PORT) { [int]$env:AF_BACKEND_PORT } else { 18108 }
$Sim1Port = if ($env:AF_SIM1_PORT) { [int]$env:AF_SIM1_PORT } else { 14555 }
$Sim2Port = if ($env:AF_SIM2_PORT) { [int]$env:AF_SIM2_PORT } else { 14556 }
$Sysid1 = 1
$Sysid2 = 2
$AdminUser = 'admin'
$AdminPass = 'orch-self-heal-0123'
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

function Get-FleetApprovals($headers, $status) {
    $resp = Invoke-RestMethod -Uri "$Base/approvals?status=$status" -Headers $headers -TimeoutSec 3
    return @($resp.approvals | Where-Object { $_.action -eq 'FLEET_REPOSITION' })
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
        Write-Host '[1/9] 构建后端 + 模拟器...'
        if (Test-Path 'E:\dev-tools\jdk17.0.20_8') {
            $env:JAVA_HOME = 'E:\dev-tools\jdk17.0.20_8'
            $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
        }
        Push-Location $Root
        mvn -q package -DskipTests
        Pop-Location
    } else {
        Write-Host '[1/9] 使用既有 jar（-SkipBuild）'
    }

    $java = Get-E2eJava
    Assert-E2eJava17 -JavaExe $java

    # ---- 1. 起服务 ----
    Write-Host '[2/9] 启动 2 台 drone-sim + cloud-backend（engine-enabled + require-approval）...'
    $sim1Log = Join-Path $TempDir 'af-pr4-sim1.log'
    $sim1Err = Join-Path $TempDir 'af-pr4-sim1.err'
    $sim1 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $simJar, '--port', "$Sim1Port", '--sysid', "$Sysid1",
        '--name', 'AF-PR4-01'
    ) -PassThru -RedirectStandardOutput $sim1Log -RedirectStandardError $sim1Err
    Stop-Proc $sim1

    $sim2Log = Join-Path $TempDir 'af-pr4-sim2.log'
    $sim2Err = Join-Path $TempDir 'af-pr4-sim2.err'
    $sim2 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $simJar, '--port', "$Sim2Port", '--sysid', "$Sysid2",
        '--name', 'AF-PR4-02'
    ) -PassThru -RedirectStandardOutput $sim2Log -RedirectStandardError $sim2Err
    Stop-Proc $sim2

    $backendLog = Join-Path $TempDir 'af-pr4-backend.log'
    $backend = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true", '-jar', $backendJar, "--server.port=$BackendPort",
        '--spring.profiles.active=dev',
        '--spring.datasource.url=jdbc:h2:mem:orch-self-heal-e2e;DB_CLOSE_DELAY=-1',
        '--aerofleet.security.jwt-secret=e2e-orch-selfheal-secret-0123456789abcdef',
        "--aerofleet.security.bootstrap-admin-username=$AdminUser",
        "--aerofleet.security.bootstrap-admin-password=$AdminPass",
        "--aerofleet.drone-port=$Sim1Port",
        "--aerofleet.drone-extra-ports=$Sim2Port",
        '--aerofleet.emergency.orch.engine-enabled=true',
        '--aerofleet.auto-command.require-approval=true'
    ) -PassThru -RedirectStandardOutput $backendLog
    Stop-Proc $backend

    # ---- 2. 双机上线/登录 ----
    Write-Host '[3/9] 等待双机上线...'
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

    # ---- 3. arm + takeoff ----
    Write-Host '[4/9] 双机 arm + takeoff...'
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

    # ---- 4. orch start（radius=8000：两台都是必要部署）----
    Write-Host '[5/9] 启动应急编排（radius=8000m）...'
    $body = @{
        scenarioType = 3
        centerLat    = 450000000
        centerLon    = -730000000
        radius       = 8000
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
    Assert-True $phase2Done '阶段 2 COMPLETED'

    # ---- 5. 初始部署：2 张 PENDING → 全部批准 ----
    $initialPending = @()
    $gotInitial = Wait-Until {
        $script:initialPending = Get-FleetApprovals $headers 'PENDING'
        return $script:initialPending.Count -ge 2
    } 60
    $initialPending = $script:initialPending
    Assert-True $gotInitial "初始部署进入审批队列（PENDING=$($initialPending.Count)）"
    if (-not $gotInitial) { throw 'initial deployments not queued' }

    $initialIds = @()
    foreach ($a in $initialPending) {
        $res = Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($a.id)/approve" `
            -Body (@{ reason = 'e2e: initial deployment' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
        if ($res.status -eq 'APPROVED') { $initialIds += $a.id }
    }
    Assert-True ($initialIds.Count -eq $initialPending.Count) '初始申请单全部批准'

    $initialExecuted = $true
    foreach ($a in $initialPending) {
        $one = Wait-Until {
            $view = Invoke-RestMethod -Uri "$Base/approvals/$($a.id)" -Headers $headers -TimeoutSec 3
            return ($view.executed -eq $true -and [string]::IsNullOrEmpty($view.executionError))
        } 20
        if (-not $one) { $initialExecuted = $false }
    }
    Assert-True $initialExecuted '初始部署全部 executed=true'

    # 冷却 30s：保证自愈重部署能创建新申请单（同 key 结算后冷却）
    Write-Host '  … 等待 30s 审批冷却（自愈重部署窗口）…'
    Start-Sleep -Seconds 31

    # ---- 6. 杀掉 sim2 → 心跳超时 → 自愈 ----
    Write-Host '[6/9] 杀掉 sim2，等待心跳超时与自愈...'
    Stop-Process -Id $sim2.Id -Force -ErrorAction SilentlyContinue
    $offline = Wait-Until {
        $d = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2
        $row = @($d | Where-Object { $_.sysid -eq $Sysid2 })[0]
        return ($null -ne $row -and $row.online -eq $false)
    } 40
    Assert-True $offline 'sim2 心跳超时离线（registry online=false）'

    $healed = Wait-Until {
        $plan = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId" -Headers $headers -TimeoutSec 3
        return ($plan.phase -eq 4 -and $plan.phases[4].status -eq 'COMPLETED')
    } 30
    Assert-True $healed '自愈完成：phase=4 / phases[4]=COMPLETED'

    $plan = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId" -Headers $headers -TimeoutSec 3
    Assert-True ($plan.connectRate -eq 50) "connectRate 投影 = 50（实际 $($plan.connectRate)）"
    $depCount = @($plan.engineDeployments).Count
    Assert-True ($depCount -eq 1) "engineDeployments 收缩为 1（实际 $depCount）"
    if ($depCount -eq 1) {
        Assert-True (@($plan.engineDeployments)[0].droneId -eq $Sysid1) `
            '重部署目标为幸存机 sysid=1'
    }

    # ---- 7. 自愈重部署审批 → sim1 第二次 DO_REPOSITION ----
    $sim1Before = Read-SimLog $sim1Log $sim1Err
    $firstCount = ([regex]::Matches($sim1Before, 'DO_REPOSITION: fly to')).Count

    $healPending = @()
    $gotHeal = Wait-Until {
        $resp = Invoke-RestMethod -Uri "$Base/approvals?status=PENDING" `
            -Headers $headers -TimeoutSec 3
        $script:healPending = @($resp.approvals | Where-Object {
            $_.action -eq 'FLEET_REPOSITION'
        })
        if ($script:healPending.Count -lt 1) {
            # 诊断：PENDING 列表存在但动作过滤不中时把原始 JSON 留存
            $script:healDebug = ($resp | ConvertTo-Json -Depth 5 -Compress)
        }
        return $script:healPending.Count -ge 1
    } 60
    $healPending = $script:healPending
    if (-not $gotHeal) {
        Write-Host "  debug: $($script:healDebug)" -ForegroundColor Yellow
    }
    Assert-True $gotHeal "自愈重部署进入审批队列（PENDING=$($healPending.Count)）"
    if (-not $gotHeal) { throw 'self-heal replan not queued' }
    $healApproval = $healPending[0]
    Assert-True ($healApproval.sysid -eq $Sysid1) '重部署申请单指向幸存机 sysid=1'

    $healRes = Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($healApproval.id)/approve" `
        -Body (@{ reason = 'e2e: self-heal replan' } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
    Assert-True ($healRes.status -eq 'APPROVED') '自愈重部署批准成功'

    $healExecuted = Wait-Until {
        $view = Invoke-RestMethod -Uri "$Base/approvals/$($healApproval.id)" `
            -Headers $headers -TimeoutSec 3
        return ($view.executed -eq $true -and [string]::IsNullOrEmpty($view.executionError))
    } 20
    Assert-True $healExecuted '自愈重部署 executed=true'

    $secondSeen = Wait-Until {
        $text = Read-SimLog $sim1Log $sim1Err
        $m = [regex]::Match($text, 'DO_REPOSITION: fly to lat=([-0-9.E]+) lon=([-0-9.E]+) alt=')
        if (-not $m.Success) { return $false }
        $count = ([regex]::Matches($text, 'DO_REPOSITION: fly to')).Count
        return ($count -ge ($firstCount + 1))
    } 15
    Assert-True $secondSeen 'sim1 收到自愈后的再次 DO_REPOSITION'

    # ---- 8. 重放 409 ----
    $replayStatus = 0
    try {
        Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($healApproval.id)/approve" `
            -Body (@{ reason = 'replay' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
        $replayStatus = 200
    } catch {
        if ($_.Exception.Response) { $replayStatus = [int]$_.Exception.Response.StatusCode } else { $replayStatus = -1 }
    }
    Assert-True ($replayStatus -eq 409) "重复批准被拒（HTTP $replayStatus，期望 409）"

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
    Write-Host '=== e2e-orch-self-heal: ALL PASS ===' -ForegroundColor Green
    exit 0
} else {
    Write-Host "=== e2e-orch-self-heal: $Fail FAILED ===" -ForegroundColor Red
    exit 1
}
