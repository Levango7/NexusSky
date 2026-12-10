# M9 审批消费通道 + 自动避障纳入审批 E2E（2026-12-02，PR3b-2 证据）
#
# 断言目标（真实链路：drone-sim 真发 OBSTACLE_REPORT / 真收 DO_REPOSITION）：
#   A1  drone-sim（sysid=9）上线，可被 REST 取证
#   A2  配置避障 + arm/takeoff 后飞机在空中（armed=true, relativeAlt>5）
#   A3  障碍场景触发 HIGH → 云端生成 PENDING 审批单（action=OBSTACLE_REPOSITION）
#       —— 申请单 params 含目标 lat/lon/alt（审批人看到的就是将要执行的坐标）
#   A4  **批准前** sim 从未收到 DO_REPOSITION（门只入队、不下发命令）
#   A5  POST /approvals/{id}/approve → APPROVED；随后 dispatcher 异步执行，
#       executed=true（事件通道 + 2s 扫描兜底）
#   A6  sim 日志出现 "DO_REPOSITION: fly to lat=..."，且经纬度与申请单参数一致
#       （真实 MAVLink COMMAND_INT 往返，不是零命令假证据）
#   A7  已执行申请单再次 approve → 409（一次性授权，不可重放）
#
# 口径：这是"自研模拟器 + 云端审批/分发"的 T2 级 E2E，不是 PX4/ArduPilot SITL，
# 更不是真机 T1 证据。DO_REPOSITION 的真机验证仍需 ArduPilot SITL/实机（重开条件见
# docs/decisions-2026-12-01-approval-workflow.md）。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-approval-dispatch.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-approval-dispatch.ps1 -SkipBuild
#
# 前置：JDK 17 + Maven（缺少 jar 时自动构建）

param([switch]$SkipBuild)

$ErrorActionPreference = 'Stop'
$Root = Resolve-Path (Join-Path $PSScriptRoot '..')
. (Join-Path $PSScriptRoot 'e2e-common.ps1')
$TempDir = Get-E2eTempDir
$Fail = 0
$script:CleanupActions = @()
$Marker = 'm9-approval-dispatch-e2e'

# ---- 端口/实体（避开 8080/18103/18105/14546-14549 常驻与其它 e2e）----
# 18105 实测被 wslrelay/com.docker.backend 的 localhost 转发占用；14549 被其它
# 常驻工具占用（实测 video2code MCP 的 TCP 会话对）。端口预检是硬门：换机先跑预检。
$BackendPort = if ($env:AF_BACKEND_PORT) { [int]$env:AF_BACKEND_PORT } else { 18106 }
$SimPort = if ($env:AF_SIM_PORT) { [int]$env:AF_SIM_PORT } else { 14552 }
$Sysid = if ($env:AF_SIM_SYSID) { [int]$env:AF_SIM_SYSID } else { 9 }
$AdminUser = 'admin'
$AdminPass = 'approval-e2e-0123'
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

# 轮询直到脚本块返回真；超时返回 $false（不抛异常）。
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

try {
    # 清理上一轮残留（只杀带本脚本标记的 java 进程）
    $stale = Stop-E2eStaleProcesses -Marker $Marker
    if ($stale -gt 0) { Write-Host "  清理残留进程 $stale 个" -ForegroundColor Yellow }

    # 端口预检：残留/常驻服务占用会让本轮假失败（先于构建，快速判错）
    foreach ($port in @($BackendPort, $SimPort)) {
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
        Write-Host '[1/7] 构建后端 + 模拟器...'
        if (Test-Path 'E:\dev-tools\jdk17.0.20_8') {
            $env:JAVA_HOME = 'E:\dev-tools\jdk17.0.20_8'
            $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
        }
        Push-Location $Root
        mvn -q package -DskipTests
        Pop-Location
    } else {
        Write-Host '[1/7] 使用既有 jar（-SkipBuild）'
    }

    $java = Get-E2eJava
    Assert-E2eJava17 -JavaExe $java

    # ---- 1. 起服务：drone-sim（standard 预算 = 超声波避障源）+ 审批开启的云端 ----
    # 障碍场景在 sim 启动 90s 后激活、持续 300s：给云端启动/arm/takeoff 留足余量。
    Write-Host '[2/7] 启动 drone-sim（obstacle 场景）+ cloud-backend（审批开启）...'
    $simLog = Join-Path $TempDir 'af-pr3b2-sim.log'
    $simErr = Join-Path $TempDir 'af-pr3b2-sim.err'
    # SimLog 走 System.err：stdout 为空是正常形态，取证必须合并两个文件
    # （2026-12-02 实测：只读 .log 时"批准前无 DO_REPOSITION"会真空通过、后续证据恒缺）。
    $sim = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true",
        '-jar', $simJar, '--port', "$SimPort", '--sysid', "$Sysid",
        '--name', 'AF-PR3B2-09', '--budget', 'standard', '--obstacle',
        '--scenario', 'obstacle:90:300:1.0:0'
    ) -PassThru -RedirectStandardOutput $simLog `
        -RedirectStandardError $simErr
    Stop-Proc $sim

    $backendLog = Join-Path $TempDir 'af-pr3b2-backend.log'
    $backend = Start-Process -FilePath $java -ArgumentList @(
        "-D$Marker=true",
        '-jar', $backendJar, "--server.port=$BackendPort",
        '--spring.profiles.active=dev',
        '--spring.datasource.url=jdbc:h2:mem:approval-dispatch-e2e;DB_CLOSE_DELAY=-1',
        '--aerofleet.security.jwt-secret=e2e-approval-secret-0123456789abcdef0123',
        "--aerofleet.security.bootstrap-admin-username=$AdminUser",
        "--aerofleet.security.bootstrap-admin-password=$AdminPass",
        "--aerofleet.drone-port=$SimPort",
        '--aerofleet.auto-command.require-approval=true',
        # 整栈预演共用临时 Redis 时，前面 suite 的流量会消耗 tenant 限流窗口
        # （默认 100/min），让「重复批准」还没进 Controller 就被 429 挡住，
        # 409 一次性授权断言因此假红（2026-12-10 实测）。只放大本测试进程额度，
        # 不改生产默认值，也不放宽 409 语义。
        '--aerofleet.tenant.rate-limit=100000'
    ) -PassThru -RedirectStandardOutput $backendLog
    Stop-Proc $backend

    # ---- 2. 等设备上线 ----
    Write-Host '[3/7] 等待 drone-sim 上线（dev profile 全量启动约需 30-60s）...'
    $online = Wait-Until {
        $drones = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 2
        return @($drones | Where-Object { $_.sysid -eq $Sysid -and $_.online }).Count -gt 0
    } 150
    Assert-True $online "drone-sim 上线（sysid=$Sysid）"
    if (-not $online) { throw 'drone-sim never came online' }

    # ---- 3. 登录（审批需要可归属身份：JWT subject）----
    Write-Host '[4/7] 登录 bootstrap admin 取审批身份...'
    $login = Invoke-RestMethod -Method Post -Uri "$Base/auth/login" `
        -Body (@{ username = $AdminUser; password = $AdminPass } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -TimeoutSec 10
    $token = $login.token
    Assert-True (-not [string]::IsNullOrEmpty($token)) '登录返回非空 JWT'
    $headers = @{ Authorization = "Bearer $token" }

    # ---- 4. 配置避障 + arm/takeoff ----
    Write-Host '[5/7] 配置避障（WAYPOINT_OFFSET）并 arm/takeoff...'
    $cfg = @{
        sysid           = $Sysid
        safetyDistanceM = 5.0
        emergencyHoverM = 2.0
        mode            = 'WAYPOINT_OFFSET'
        enabled         = $true
        maxSpeedMs      = 10.0
    } | ConvertTo-Json
    $cfgResp = Invoke-RestMethod -Method Post -Uri "$Base/obstacle/config" -Body $cfg `
        -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
    Assert-True ($cfgResp.mode -eq 'WAYPOINT_OFFSET') "避障配置已生效（mode=$($cfgResp.mode)）"

    Invoke-RestMethod -Method Post -Uri "$Base/drones/$Sysid/commands" `
        -Body (@{ type = 'arm' } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
    $armed = Wait-Until {
        $d = Invoke-RestMethod -Uri "$Base/drones/$Sysid" -TimeoutSec 2
        return $d.armed -eq $true
    } 30
    Assert-True $armed 'arm 生效（可见 armed=true）'

    Invoke-RestMethod -Method Post -Uri "$Base/drones/$Sysid/commands" `
        -Body (@{ type = 'takeoff'; alt = 30 } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10 | Out-Null
    $airborne = Wait-Until {
        $d = Invoke-RestMethod -Uri "$Base/drones/$Sysid" -TimeoutSec 2
        return ($null -ne $d.relativeAlt) -and ($d.relativeAlt -gt 5)
    } 40
    Assert-True $airborne 'takeoff 生效（空中 relativeAlt>5）'

    # ---- 5. 等 HIGH 障碍 → PENDING 申请单（批准前不得有任何命令）----
    Write-Host '[6/7] 等待障碍场景触发并生成待批申请单...'
    $pending = $null
    $gotPending = Wait-Until {
        $resp = Invoke-RestMethod -Uri "$Base/approvals?status=PENDING" `
            -Headers $headers -TimeoutSec 3
        $match = @($resp.approvals | Where-Object {
            $_.sysid -eq $Sysid -and $_.action -eq 'OBSTACLE_REPOSITION'
        }) | Select-Object -First 1
        if ($match) { $script:pendingApproval = $match; return $true }
        return $false
    } 180
    $pending = $script:pendingApproval
    Assert-True $gotPending 'HIGH 障碍触发 PENDING 审批单（OBSTACLE_REPOSITION）'
    if (-not $gotPending) { throw 'no pending approval' }
    Assert-True ($pending.executed -eq $false) '批准前 executed=false'
    Assert-True (($null -ne $pending.params.lat) -and ($null -ne $pending.params.lon) -and
        ($null -ne $pending.params.alt)) '申请单 params 含目标 lat/lon/alt（审批所见=将执行）'

    # 批准前：sim 绝不应收到 DO_REPOSITION（门只入队）
    Start-Sleep -Milliseconds 800
    $simText = ''
    foreach ($f in @($simLog, $simErr)) {
        if (Test-Path $f) { $simText += (Get-Content -Raw -Path $f) }
    }
    Assert-True (-not ($simText -match 'DO_REPOSITION')) '批准前 sim 未收到 DO_REPOSITION（门未下发）'

    # ---- 6. 批准 → dispatcher 异步执行 → sim 真收到命令 ----
    Write-Host '[7/7] 批准申请单，等待 dispatcher 执行...'
    $approved = Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($pending.id)/approve" `
        -Body (@{ reason = 'e2e: obstacle reposition approved' } | ConvertTo-Json) `
        -ContentType 'application/json; charset=utf-8' -Headers $headers -TimeoutSec 10
    Assert-True ($approved.status -eq 'APPROVED') "批准响应 APPROVED（实际 $($approved.status)）"

    $executed = Wait-Until {
        $view = Invoke-RestMethod -Uri "$Base/approvals/$($pending.id)" `
            -Headers $headers -TimeoutSec 3
        if ($view.executed -eq $true) { $script:executedView = $view; return $true }
        return $false
    } 20
    Assert-True $executed 'dispatcher 异步执行完成（executed=true）'
    if ($executed) {
        Assert-True ([string]::IsNullOrEmpty($script:executedView.executionError)) `
            "执行无错误（executionError=$($script:executedView.executionError)）"
    }

    $sawCommand = Wait-Until {
        $text = ''
        foreach ($f in @($simLog, $simErr)) {
            if (Test-Path $f) { $text += (Get-Content -Raw -Path $f) }
        }
        if ($text -match 'DO_REPOSITION: fly to lat=') { $script:simReposition = $text; return $true }
        return $false
    } 15
    Assert-True $sawCommand 'sim 收到 DO_REPOSITION（真实 MAVLink COMMAND_INT 往返）'
    if ($sawCommand) {
        # 经纬度必须等于申请单里审批人看到的坐标（ll 格式化双精度，按 1e-5° ≈ 1.1m 容差）
        $m = [regex]::Match($script:simReposition,
            'DO_REPOSITION: fly to lat=([-0-9.E]+) lon=([-0-9.E]+) alt=[-0-9.]+m')
        Assert-True $m.Success 'sim 日志可解析 DO_REPOSITION 目标坐标'
        if ($m.Success) {
            $simLat = [double]::Parse($m.Groups[1].Value, [Globalization.CultureInfo]::InvariantCulture)
            $simLon = [double]::Parse($m.Groups[2].Value, [Globalization.CultureInfo]::InvariantCulture)
            $apprLat = [double]$pending.params.lat
            $apprLon = [double]$pending.params.lon
            Assert-True ([math]::Abs($simLat - $apprLat) -le 1e-5) `
                "sim 目标纬度与申请单一致（sim=$simLat approval=$apprLat）"
            Assert-True ([math]::Abs($simLon - $apprLon) -le 1e-5) `
                "sim 目标经度与申请单一致（sim=$simLon approval=$apprLon）"
        }
    }

    # ---- 7. 一次性授权：重复批准必须 409 ----
    $replayStatus = 0
    try {
        Invoke-RestMethod -Method Post -Uri "$Base/approvals/$($pending.id)/approve" `
            -Body (@{ reason = 'replay' } | ConvertTo-Json) `
            -ContentType 'application/json; charset=utf-8' -Headers $headers `
            -TimeoutSec 10 | Out-Null
        $replayStatus = 200
    } catch {
        if ($_.Exception.Response) {
            $replayStatus = [int]$_.Exception.Response.StatusCode
        } else {
            $replayStatus = -1
        }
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
    Write-Host '=== e2e-approval-dispatch: ALL PASS ===' -ForegroundColor Green
    exit 0
} else {
    Write-Host "=== e2e-approval-dispatch: $Fail FAILED ===" -ForegroundColor Red
    exit 1
}
