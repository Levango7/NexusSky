# M9 应急编排引擎云端接入 E2E（2026-12-01，PR3a 证据）
#
# 断言目标（引擎只读模式：不向任何无人机下发命令）：
#   M1  双 drone-sim（sysid=1/2）在线，cloud-backend 引擎开关=true
#   M2  POST /emergency/orch/start 返回 planId，且计划台账出现 enginePlanId
#   M3  阶段 0（测绘）/1（覆盖规划）/2（组网部署）自动完成 → COMPLETED
#   M4  阶段 3（持续服务）保持 RUNNING（tick 驱动，不自动结束）
#   M5  覆盖率 > 0（来自 CoverageOptimizer，用真实机队快照）
#   M6  connectRate 保持 0（引擎无组网集成时的占位 100% 不投影——不造 100% 连通假证据）
#   M7  GET /emergency/orch/{id}/coverage 可查，deployments/uncoveredAreas 为数组
#   M8  abort → 计划 ABORTED，阶段 3 ABORTED
#
# 口径：这是"模拟器多机 + 云端引擎接入"的 E2E（T2 级），不是真机 T1 证据。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-emergency-orch-engine.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-emergency-orch-engine.ps1 -SkipBuild
#
# 前置：JDK 17 + Maven（缺少 jar 时自动构建）

param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$Root = Resolve-Path (Join-Path $PSScriptRoot '..')
. (Join-Path $PSScriptRoot 'e2e-common.ps1')
$TempDir = Get-E2eTempDir
$Fail = 0
$script:CleanupActions = @()
$Marker = 'm9-orch-e2e'

# ---- 端口配置（避开 8080/14540 常驻服务）----
$BackendPort = if ($env:AF_BACKEND_PORT) { [int]$env:AF_BACKEND_PORT } else { 18103 }
$Sim1Port = 14546
$Sim2Port = 14547
$Sysid1 = 1
$Sysid2 = 2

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

try {
    # 清理上一轮残留（只杀带本脚本标记的 java 进程）
    $stale = Stop-E2eStaleProcesses -Marker $Marker
    if ($stale -gt 0) { Write-Host "  清理残留进程 $stale 个" -ForegroundColor Yellow }

    # 端口预检：残留/常驻服务占用会让本轮假失败（先于构建，快速判错）
    foreach ($port in @($BackendPort, $Sim1Port, $Sim2Port)) {
        $udp = Get-NetUDPEndpoint -LocalPort $port -ErrorAction SilentlyContinue
        $tcp = Get-NetTCPConnection -LocalPort $port -ErrorAction SilentlyContinue
        if ($udp -or $tcp) {
            Write-Host "  [FAIL] 端口 $port 已被占用（UDP/TCP 监听）" -ForegroundColor Red
            $Fail++
            throw "port busy: $port"
        }
    }

    # ---- 0. 构建缺失 jar ----
    $backendJar = Get-E2eJar -Root $Root -Module 'cloud-backend' -Jar 'aerofleet-cloud-backend-0.1.0-SNAPSHOT.jar'
    $simJar = Get-E2eJar -Root $Root -Module 'drone-sim' -Jar 'aerofleet-drone-sim-0.1.0-SNAPSHOT-shaded.jar'
    if (-not $SkipBuild -or -not (Test-Path $backendJar) -or -not (Test-Path $simJar)) {
        Write-Host '[1/6] 构建后端 + 模拟器...'
        if (Test-Path 'E:\dev-tools\jdk17.0.20_8') {
            $env:JAVA_HOME = 'E:\dev-tools\jdk17.0.20_8'
            $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
        }
        Push-Location $Root
        mvn -q package -DskipTests
        Pop-Location
    } else {
        Write-Host '[1/6] 使用既有 jar（-SkipBuild）'
    }

    $java = Get-E2eJava
    Assert-E2eJava17 -JavaExe $java

    # ---- 1. 起服务（双模拟器 + 引擎开启的云端）----
    Write-Host '[2/6] 启动 2 台 drone-sim + cloud-backend（engine-enabled=true）...'
    $sim1Log = Join-Path $TempDir 'af-m9-orch-sim1.log'
    $sim1 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true",
        '-jar', $simJar, '--port', "$Sim1Port", '--sysid', "$Sysid1", '--name', 'AF-M9-01'
    ) -PassThru -RedirectStandardOutput $sim1Log `
        -RedirectStandardError (Join-Path $TempDir 'af-m9-orch-sim1.err')
    Stop-Proc $sim1

    $sim2Log = Join-Path $TempDir 'af-m9-orch-sim2.log'
    $sim2 = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true",
        '-jar', $simJar, '--port', "$Sim2Port", '--sysid', "$Sysid2", '--name', 'AF-M9-02'
    ) -PassThru -RedirectStandardOutput $sim2Log `
        -RedirectStandardError (Join-Path $TempDir 'af-m9-orch-sim2.err')
    Stop-Proc $sim2

    $backendLog = Join-Path $TempDir 'af-m9-orch-backend.log'
    $backend = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true",
        '-jar', $backendJar, "--server.port=$BackendPort",
        '--spring.profiles.active=dev',
        '--spring.datasource.url=jdbc:h2:mem:m9-orch-e2e;DB_CLOSE_DELAY=-1',
        '--aerofleet.security.jwt-secret=e2e-test-secret-0123456789abcdef0123456789abcdef',
        "--aerofleet.drone-port=$Sim1Port",
        "--aerofleet.drone-extra-ports=$Sim2Port",
        '--aerofleet.emergency.orch.engine-enabled=true'
    ) -PassThru -RedirectStandardOutput $backendLog
    Stop-Proc $backend

    # ---- 2. 等两台设备上线 ----
    Write-Host '[3/6] 等待双机上线（dev profile 全量启动约需 30-50s）...'
    $bothOnline = $false
    for ($i = 0; $i -lt 160; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $drones = (Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2)
            $has1 = @($drones) | Where-Object { $_.sysid -eq $Sysid1 -and $_.online }
            $has2 = @($drones) | Where-Object { $_.sysid -eq $Sysid2 -and $_.online }
            if ($has1 -and $has2) { $bothOnline = $true; break }
        } catch {}
    }
    Assert-True $bothOnline "双机上线（sysid=$Sysid1/$Sysid2）"

    # ---- 3. 启动编排计划 ----
    Write-Host '[4/6] 启动 M9 编排计划（场景=3 自定义，灾区中心 45N/73W，半径 2000m）...'
    $body = @{
        scenarioType = 3
        centerLat    = 450000000
        centerLon    = -730000000
        radius       = 2000
        droneIds     = @($Sysid1, $Sysid2)
    } | ConvertTo-Json
    $started = Invoke-RestMethod -Method Post -Uri "$Base/emergency/orch/start" `
        -Body $body -ContentType 'application/json' -TimeoutSec 10
    $planId = $started.planId
    Assert-True ($planId -gt 0) "planId 返回（$planId）"
    if (-not ($planId -gt 0)) { throw 'no planId' }

    # ---- 4. 轮询进度（引擎异步执行阶段 0-2）----
    Write-Host '[5/6] 轮询五阶段进度（引擎异步执行 0→2，上限 30s）...'
    $plan = $null
    $done = $false
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $plan = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId" -TimeoutSec 3
            if ($plan.enginePlanId -and $plan.phases[2].status -eq 'COMPLETED') { $done = $true; break }
        } catch {}
    }
    Assert-True ($null -ne $plan.enginePlanId) "计划台账出现 enginePlanId（$($plan.enginePlanId)）"
    Assert-True $done '阶段 2 完成（引擎已执行到持续服务）'
    Assert-True ($plan.phases[0].status -eq 'COMPLETED') "阶段 0 测绘 COMPLETED（实际 $($plan.phases[0].status)）"
    Assert-True ($plan.phases[1].status -eq 'COMPLETED') "阶段 1 覆盖规划 COMPLETED（实际 $($plan.phases[1].status)）"
    Assert-True ($plan.phases[2].status -eq 'COMPLETED') "阶段 2 组网部署 COMPLETED（实际 $($plan.phases[2].status)）"
    Assert-True ($plan.phases[3].status -eq 'RUNNING') "阶段 3 持续服务 RUNNING（实际 $($plan.phases[3].status)）"
    Assert-True ($plan.phases[4].status -eq 'PENDING') "阶段 4 自愈 PENDING（实际 $($plan.phases[4].status)）"
    Assert-True ($plan.coverageRate -gt 0) "覆盖率 > 0（实际 $($plan.coverageRate)）"
    Assert-True ($plan.connectRate -eq 0) "connectRate 保持 0（不投影引擎占位 100%，实际 $($plan.connectRate)）"

    # ---- 5. 覆盖信息端点形状 ----
    $coverage = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId/coverage" -TimeoutSec 5
    Assert-True ($coverage.coverageRate -gt 0) "coverage 端点覆盖率 > 0（实际 $($coverage.coverageRate)）"
    Assert-True ($null -ne $coverage.deployments) 'coverage.deployments 为数组'
    Assert-True ($null -ne $coverage.uncoveredAreas) 'coverage.uncoveredAreas 为数组'

    # ---- 6. abort → 阶段 3 ABORTED ----
    Write-Host '[6/6] abort 编排计划...'
    $aborted = Invoke-RestMethod -Method Post -Uri "$Base/emergency/orch/$planId/abort" `
        -ContentType 'application/json' -TimeoutSec 10
    Assert-True ($aborted.status -eq 'ABORTED') "abort 响应 ABORTED（实际 $($aborted.status)）"
    $after = Invoke-RestMethod -Uri "$Base/emergency/orch/$planId" -TimeoutSec 5
    Assert-True ($after.status -eq 'ABORTED') "计划状态 ABORTED（实际 $($after.status)）"
    Assert-True ($after.phases[3].status -eq 'ABORTED') "阶段 3 被引擎置 ABORTED（实际 $($after.phases[3].status)）"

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
    Write-Host '=== e2e-emergency-orch-engine: ALL PASS ===' -ForegroundColor Green
    exit 0
} else {
    Write-Host "=== e2e-emergency-orch-engine: $Fail FAILED ===" -ForegroundColor Red
    exit 1
}
