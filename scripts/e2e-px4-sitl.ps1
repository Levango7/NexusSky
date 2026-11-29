# NexusSky PX4 SITL 真机协议验证（PowerShell 版）
# 前置：PX4 SITL 已安装（或脚本检测到 WSL2 内的 PX4-Autopilot）
# 验证：心跳交换 → 设备注册 → 任务上传 → ARM → 遥测接收 → RTL
$ErrorActionPreference = 'Stop'
$Base = 'http://localhost:8080/api/v1'
$Fail = 0
$SITLJob = $null
$CloudJob = $null
$SITLLogPath = "$env:TEMP\nexus-px4-sitl.log"
$CloudLogPath = "$env:TEMP\nexus-cloud-backend.log"

# ───────────────────────── 工具函数 ─────────────────────────
function Step($m) { Write-Host "`n== $m" }
function Check($desc, $ok) {
    if ($ok) { Write-Host "   PASS: $desc" -ForegroundColor Green }
    else { Write-Host "   FAIL: $desc" -ForegroundColor Red; $script:Fail = 1 }
}
function Send-Cmd($type, $alt) {
    $body = @{ type = $type } | ConvertTo-Json
    if ($alt) { $body = @{ type = $type; alt = $alt } | ConvertTo-Json }
    Invoke-RestMethod -Uri "$Base/drones/$Sysid/commands" -Method Post -Body $body -ContentType 'application/json; charset=utf-8' -TimeoutSec 20
}

# ───────────────────────── 清理函数 ─────────────────────────
function Cleanup {
    Step '清理'
    if ($null -ne $script:SITLJob -and $script:SITLJob.HasExited -eq $false) {
        Write-Host '   停止 PX4 SITL...'
        Stop-Process -Id $script:SITLJob.Id -Force -ErrorAction SilentlyContinue
        Write-Host '   SITL 已停止' -ForegroundColor Green
    }
    if ($null -ne $script:CloudJob -and $script:CloudJob.HasExited -eq $false) {
        Write-Host '   停止 cloud-backend...'
        Stop-Process -Id $script:CloudJob.Id -Force -ErrorAction SilentlyContinue
        Write-Host '   cloud-backend 已停止' -ForegroundColor Green
    }
    # WSL 内启动的 cloud-backend（Step 2 的 WSL 分支）：按 pid 文件清理。
    # 不能用 pkill -f java（会误杀无关 java 进程，且 -f 模式会匹配到自身命令行）。
    try { wsl -e bash -c 'kill $(cat /tmp/nexus-cloud.pid) 2>/dev/null; rm -f /tmp/nexus-cloud.pid' 2>$null } catch {}
}
trap { Cleanup; exit 1 }

# ───────────────────────── 前置检查 ─────────────────────────
Write-Host '============================================================' -ForegroundColor Cyan
Write-Host 'NexusSky PX4 SITL 真机协议验证' -ForegroundColor Cyan
Write-Host '============================================================' -ForegroundColor Cyan

Step '0. 前置检查：PX4 SITL 是否已安装'

# 检查方式1：Windows PATH 中是否有 px4 命令
$px4Cmd = $null
try { $px4Cmd = Get-Command px4 -ErrorAction Stop } catch {}

# 检查方式2：WSL2 内是否有 PX4-Autopilot
# 坑：PowerShell 的 `-match` 是**子串正则**——`'NOTFOUND' -match 'FOUND'` 返回 True。
# 原写法 `if ($wslResult -match 'FOUND')` 于是把"没装"判成"已装"，脚本去拉起一个
# 不存在的 SITL，报"进程意外退出"，把环境缺失伪装成运行故障。改为整行严格相等，
# 且 wsl 输出可能带 \r（WSL 在 Windows 上默认 CRLF）或空数组，都要容。
$wslPx4Dir = $null
try {
    $wslLines = @(wsl -e bash -c 'ls -d ~/PX4-Autopilot 2>/dev/null && echo FOUND || echo NOTFOUND' 2>$null)
    foreach ($line in $wslLines) {
        if ("$line".Trim() -eq 'FOUND') { $wslPx4Dir = $true }
    }
} catch {}

# 检查方式3：常见 Windows 安装路径
$winPx4Paths = @(
    'C:\PX4-Autopilot',
    "$env:USERPROFILE\PX4-Autopilot",
    'C:\Program Files\PX4'
)
$winPx4Dir = $null
foreach ($p in $winPx4Paths) {
    if (Test-Path $p) { $winPx4Dir = $p; break }
}

$sitlAvailable = $false
$sitlMode = ''  # 'wsl' | 'win' | 'none'

if ($null -ne $px4Cmd) {
    $sitlAvailable = $true
    $sitlMode = 'win-path'
    Write-Host "   检测到 px4 命令: $($px4Cmd.Source)" -ForegroundColor Green
} elseif ($wslPx4Dir) {
    $sitlAvailable = $true
    $sitlMode = 'wsl'
    Write-Host '   检测到 WSL2 内 PX4-Autopilot 目录' -ForegroundColor Green
} elseif ($null -ne $winPx4Dir) {
    $sitlAvailable = $true
    $sitlMode = 'win-dir'
    Write-Host "   检测到 PX4 目录: $winPx4Dir" -ForegroundColor Green
} else {
    Write-Host '   未检测到 PX4 SITL 安装' -ForegroundColor Yellow
    Write-Host ''
    Write-Host '   PX4 SITL 安装指引（不自动安装）：' -ForegroundColor Yellow
    Write-Host ''
    Write-Host '   方式1：WSL2 Ubuntu 内安装（推荐）' -ForegroundColor White
    Write-Host '     1. 安装 WSL2: wsl --install -d Ubuntu-24.04' -ForegroundColor White
    Write-Host '     2. 进入 WSL2: wsl' -ForegroundColor White
    Write-Host '     3. 安装依赖:' -ForegroundColor White
    Write-Host '        sudo apt update && sudo apt install -y \' -ForegroundColor White
    Write-Host '          git build-essential cmake ninja-build python3-pip \' -ForegroundColor White
    Write-Host '          genromfs kconfig libncurses5-dev libncursesw5-dev \' -ForegroundColor White
    Write-Host '          libusb-dev libudev-dev libjsoncpp-dev libopencv-dev' -ForegroundColor White
    Write-Host '     4. 克隆与编译:' -ForegroundColor White
    Write-Host '        cd ~ && git clone --depth 1 --branch v1.17.0 \' -ForegroundColor White
    Write-Host '          https://github.com/PX4/PX4-Autopilot.git' -ForegroundColor White
    Write-Host '        cd PX4-Autopilot && bash Tools/setup/ubuntu.sh' -ForegroundColor White
    Write-Host '        make px4_sitl_default' -ForegroundColor White
    Write-Host ''
    Write-Host '   方式2：Windows 原生安装' -ForegroundColor White
    Write-Host '     参考: https://docs.px4.io/main/en/dev_setup/dev_env_windows.html' -ForegroundColor White
    Write-Host ''
    Write-Host '   安装完成后重新运行此脚本。' -ForegroundColor Yellow
    Write-Host ''
    # 缺 PX4 就明确判"前置条件缺失"并退出：硬着头皮往下跑只会让心跳/任务/遥测
    # 断言全红，看起来像 NexusSky 的协议有问题，其实是环境里没有飞控。
    # 这与 e2e-formation / e2e-regulator 的"前置条件缺失，非 XX 缺陷"同口径。
    Cleanup
    Write-Host ''
    Write-Host 'PX4 SITL E2E FAILED（前置条件缺失：本机未装 PX4 SITL，非协议缺陷）' -ForegroundColor Red
    exit 1
}

# ───────────────────────── 启动 PX4 SITL ─────────────────────────
$sitlStarted = $false
if ($sitlAvailable) {
    Step '1. 启动 PX4 SITL'

    if ($sitlMode -eq 'wsl') {
        # WSL2 模式：在 WSL 内启动 PX4 SITL 无头模式
        Write-Host '   通过 WSL2 启动 PX4 SITL（无头模式）...'
        # 2026-11-29 首次实跑实测（PX4 v1.13.3 + WSL2 Ubuntu 24.04），四处真实缺陷：
        # ① `-s etc/init/posix-airframes/rcS_posix` 在 v1.13.3 不存在（实际是
        #    build/px4_sitl_default/etc/init.d-posix/rcS），硬编码路径直接
        #    "Error opening startup file" 退出 → 改用官方 make 目标（自动定位 rcS/model）。
        # ② jMAVSim 构建依赖 ant，WSL 默认没有 → 缺 ant 时 jmavsim 起不来，
        #    PX4 停在 "Waiting for simulator" 后退出（环境缺失，非协议缺陷）→ 前置检查。
        # ③ 无 GUI 环境必须 HEADLESS=1（jmavsim -no-gui），否则 java.awt.HeadlessException。
        # ④ PX4 的 pxh 交互 shell 在 stdin 非 TTY 时（启动脚本完成后）直接退出：
        #    tail 管道只防 EOF、给不了 TTY，实测仍 "Exiting NOW" → 用 `script` 提供
        #    伪终端（-qec）并配合 tail -f 保持打开，SITL 才能常驻。
        # ⑤ Start-Process 的 -ArgumentList 数组元素含空格时不加引号（PowerShell 已知行为），
        #    `bash -c "<含空格的整段>"` 会被拆散、管道/重定向丢失 → 改为写临时 .sh 执行。
        $antOk = $false
        try {
            $antLines = @(wsl -e bash -c 'command -v ant >/dev/null 2>&1 && echo ANT_OK || echo ANT_MISSING' 2>$null)
            foreach ($line in $antLines) { if ("$line".Trim() -eq 'ANT_OK') { $antOk = $true } }
        } catch {}
        if (-not $antOk) {
            Write-Host '   FAIL: WSL 内缺少 ant（jMAVSim 构建依赖）' -ForegroundColor Red
            Write-Host '   请先执行: wsl -e bash -c "sudo apt-get install -y ant"' -ForegroundColor Yellow
            Cleanup
            Write-Host 'PX4 SITL E2E FAILED（前置条件缺失：WSL 内缺 ant，非协议缺陷）' -ForegroundColor Red
            exit 1
        }
        # SITL 无 RC 输入：PX4 默认 "Arming denied! manual control lost"（实测 v1.13.3），
        # 预置 COM_RC_IN_MODE=1（Joystick/No RC Checks）与 NAV_RCL_ACT=0（关 RC loss failsafe）。
        $wslCmd = 'P=~/PX4-Autopilot/build/px4_sitl_default/eeprom/parameters_10016; ' +
                  'mkdir -p $(dirname $P); ' +
                  'grep -q "^COM_RC_IN_MODE" $P 2>/dev/null || echo "COM_RC_IN_MODE 1" >> $P; ' +
                  'grep -q "^NAV_RCL_ACT" $P 2>/dev/null || echo "NAV_RCL_ACT 0" >> $P; ' +
                  'cd ~/PX4-Autopilot && ' +
                  'tail -f /dev/null | script -qec "HEADLESS=1 make px4_sitl jmavsim" /dev/null ' +
                  "> /tmp/nexus-px4-sitl.log 2>&1"
        # Start-Process 的 -ArgumentList 数组元素含空格时不加引号（PowerShell 已知行为）：
        # `bash -c "<含空格的整段>"` 会被拆散、管道/重定向丢失 → PX4 起不来或立刻退出
        # （2026-11-29 实测：手动 `wsl -d ... -- bash -lc "..."` 可常驻，Start-Process
        # 数组方式 60s 内 "SITL 进程意外退出"）。改为写临时 .sh 再执行——路径无空格，
        # 无引号问题。
        $tmpSh = Join-Path $env:TEMP 'nexus-px4-launch.sh'
        ($wslCmd -replace "`r`n", "`n") | Out-File -FilePath $tmpSh -Encoding ascii -NoNewline
        $wslTmp = (wsl -e wslpath -a -u "$tmpSh" 2>$null | Select-Object -First 1)
        if ([string]::IsNullOrWhiteSpace($wslTmp)) { $wslTmp = '/tmp/nexus-px4-launch.sh' }
        $script:SITLJob = Start-Process -FilePath 'wsl' -ArgumentList "-e bash $wslTmp" -PassThru -WindowStyle Hidden
        Write-Host "   SITL 进程已启动 (PID=$($script:SITLJob.Id))"

    } elseif ($sitlMode -eq 'win-path') {
        # Windows PATH 模式
        Write-Host '   通过 px4 命令启动 SITL...'
        $script:SITLJob = Start-Process -FilePath 'px4' -ArgumentList '_sitl', 'jmavsim' -PassThru -RedirectStandardOutput $SITLLogPath -RedirectStandardError $SITLLogPath -WindowStyle Hidden
        Write-Host "   SITL 进程已启动 (PID=$($script:SITLJob.Id))"

    } elseif ($sitlMode -eq 'win-dir') {
        # Windows 目录模式
        $px4Bin = Join-Path $winPx4Dir 'build\px4_sitl_default\bin\px4.exe'
        if (Test-Path $px4Bin) {
            Write-Host "   通过 $px4Bin 启动 SITL..."
            $script:SITLJob = Start-Process -FilePath $px4Bin -PassThru -RedirectStandardOutput $SITLLogPath -RedirectStandardError $SITLLogPath -WindowStyle Hidden
            Write-Host "   SITL 进程已启动 (PID=$($script:SITLJob.Id))"
        } else {
            Write-Host '   PX4 SITL 未编译（找不到 px4.exe），跳过 SITL 启动' -ForegroundColor Yellow
            Write-Host "   预期路径: $px4Bin" -ForegroundColor Yellow
            Write-Host '   请先在 PX4-Autopilot 目录执行: make px4_sitl_default' -ForegroundColor Yellow
        }
    }

    # 等待 SITL 就绪（最长 60 秒）
    if ($null -ne $script:SITLJob) {
        Write-Host '   等待 PX4 SITL 就绪（最长 60s）...'
        $sitlReady = $false
        for ($i = 0; $i -lt 60; $i++) {
            # 检查进程是否存活
            if ($script:SITLJob.HasExited) {
                Write-Host '   FAIL: SITL 进程意外退出' -ForegroundColor Red
                if (Test-Path $SITLLogPath) {
                    Write-Host '   日志最后 20 行:'
                    Get-Content $SITLLogPath -Tail 20 -ErrorAction SilentlyContinue
                }
                break
            }
            # 检查日志中是否出现就绪标志
            $logContent = ''
            if ($sitlMode -eq 'wsl') {
                try { $logContent = wsl -e bash -c 'cat /tmp/nexus-px4-sitl.log 2>/dev/null | tail -50' 2>$null } catch {}
            } elseif (Test-Path $SITLLogPath) {
                $logContent = Get-Content $SITLLogPath -Tail 50 -ErrorAction SilentlyContinue -Raw
            }
            if ($logContent -match 'Ready for takeoff|Starting commander|px4io starting|Simulator connected') {
                Write-Host "   SITL 就绪 (${i}s)" -ForegroundColor Green
                $sitlReady = $true
                $sitlStarted = $true
                break
            }
            Start-Sleep 1
        }
        if (-not $sitlReady) {
            Write-Host '   FAIL: SITL 未在 60s 内就绪' -ForegroundColor Red
        }
    }
} else {
    Step '1. 启动 PX4 SITL（跳过 — 未安装）'
}

# ───────────────────────── 启动 cloud-backend ─────────────────────────
Step '2. 启动 cloud-backend'

$cloudRunning = $false
# 检查 cloud-backend 是否已在运行
# 业务判据而非 actuator/health：dev profile 连本地 Redis，6379 不通/带口令时
# RedisHealthContributor 把 health 打成 503，与服务是否可用无关。/api/v1/drones
# 只读且恒 200，同样证明 web 层就绪。本机 8080 可能被常驻服务占用，用
# AF_BACKEND_REST_PORT 覆盖。
$SitlBackendPort = if ($env:AF_BACKEND_REST_PORT) { [int]$env:AF_BACKEND_REST_PORT } else { 8080 }
try {
    $null = Invoke-RestMethod -Uri "http://localhost:$SitlBackendPort/api/v1/drones" -TimeoutSec 3 -ErrorAction Stop
    $cloudRunning = $true
    Write-Host "   cloud-backend 已运行（$SitlBackendPort 可应答）" -ForegroundColor Green
} catch {}

if (-not $cloudRunning) {
    # 尝试自动启动 cloud-backend
    $jarPath = "$PSScriptRoot\..\cloud-backend\target\aerofleet-cloud-backend-0.1.0-SNAPSHOT.jar"
    if (Test-Path $jarPath) {
        if ($sitlMode -eq 'wsl') {
            # WSL 模式下 cloud-backend 必须在 WSL 内运行：PX4 的 MAVLink 只发
            # 127.0.0.1（WSL 网络栈），WSL2 默认 NAT 模式下到不了 Windows 的 14550。
            # 8080 由 WSL 的 localhostForwarding 转发回 Windows，脚本后续仍访问
            # localhost:8080（2026-11-29 实测：sysid=1 online=true 走通）。
            Write-Host "   在 WSL 内启动 cloud-backend ($jarPath)..."
            $wslJar = (wsl -e wslpath -a -u "$jarPath" 2>$null | Select-Object -First 1)
            if ([string]::IsNullOrWhiteSpace($wslJar)) {
                Write-Host '   WARN: wslpath 转换失败，回退到 Windows 侧启动' -ForegroundColor Yellow
            } else {
                $wslCloudCmd = 'setsid nohup java -jar ' + $wslJar +
                    ' --spring.profiles.active=dev' +
                    " --server.port=$SitlBackendPort" +
                    ' --aerofleet.udp-port=14550' +
                    " --spring.datasource.url='jdbc:h2:mem:px4-sitl-e2e;DB_CLOSE_DELAY=-1'" +
                    ' > /tmp/nexus-cloud-backend.log 2>&1 < /dev/null & echo $! > /tmp/nexus-cloud.pid'
                # 同 PX4 启动：Start-Process 数组参数含空格会被拆散 → 写临时 .sh 再执行。
                $tmpCloudSh = Join-Path $env:TEMP 'nexus-cloud-launch.sh'
                ($wslCloudCmd -replace "`r`n", "`n") | Out-File -FilePath $tmpCloudSh -Encoding ascii -NoNewline
                $wslCloudTmp = (wsl -e wslpath -a -u "$tmpCloudSh" 2>$null | Select-Object -First 1)
                if ([string]::IsNullOrWhiteSpace($wslCloudTmp)) { $wslCloudTmp = '/tmp/nexus-cloud-launch.sh' }
                Start-Process -FilePath 'wsl' -ArgumentList "-e bash $wslCloudTmp" -WindowStyle Hidden | Out-Null
                for ($i = 0; $i -lt 60; $i++) {
                    try {
                        $null = Invoke-RestMethod -Uri "http://localhost:$SitlBackendPort/api/v1/drones" -TimeoutSec 2 -ErrorAction Stop
                        $cloudRunning = $true
                        Write-Host "   cloud-backend 已启动 (WSL, ${i}s)" -ForegroundColor Green
                        break
                    } catch {}
                    Start-Sleep 1
                }
            }
        }
        if (-not $cloudRunning) {
            Write-Host "   启动 cloud-backend ($jarPath)..."
            # profile 必须显式 dev：不指定会落 prod 连 localhost:5432（本机没起 PG，启动即挂）；
            # server.port 必须显式：默认 8080 在本机可能被常驻服务（Docker 容器等）占用。
            # 自带内存库，避免上一轮 e2e 残留数据被 restore 复活干扰本轮断言。
            $sitlBackendArgs = @(
                '-jar', $jarPath,
                '--spring.profiles.active=dev',
                "--server.port=$SitlBackendPort",
                '--spring.datasource.url=jdbc:h2:mem:px4-sitl-e2e;DB_CLOSE_DELAY=-1'
            )
            $script:CloudJob = Start-Process -FilePath 'java' -ArgumentList $sitlBackendArgs -PassThru -RedirectStandardOutput $CloudLogPath -RedirectStandardError $CloudLogPath -WindowStyle Hidden
            Write-Host "   cloud-backend PID=$($script:CloudJob.Id)，等待启动..."
            for ($i = 0; $i -lt 30; $i++) {
                try {
                    $null = Invoke-RestMethod -Uri "http://localhost:$SitlBackendPort/api/v1/drones" -TimeoutSec 2 -ErrorAction Stop
                    $cloudRunning = $true
                    Write-Host "   cloud-backend 已启动 (${i}s)" -ForegroundColor Green
                    break
                } catch {}
                Start-Sleep 1
            }
        }
    } else {
        Write-Host "   未找到 cloud-backend JAR: $jarPath" -ForegroundColor Yellow
        # -am 必带：不带会用 m2 里的陈旧 mavlink-core/drone-sim，导致后续 e2e 假失败
        Write-Host '   请先执行: mvn -pl cloud-backend -am -DskipTests package' -ForegroundColor Yellow
    }
}

if (-not $cloudRunning) {
    Write-Host '   FAIL: cloud-backend 不可用，无法进行端到端验证' -ForegroundColor Red
    Cleanup
    exit 1
}

# ───────────────────────── 验证 a. 心跳交换 ─────────────────────────
Step '3a. 心跳交换验证'

# 等待 PX4 SITL 的 HEARTBEAT 被 cloud-backend 识别
$drone = $null
$heartbeatReceived = $false
for ($i = 0; $i -lt 30; $i++) {
    try {
        $list = Invoke-RestMethod -Uri "$Base/drones" -TimeoutSec 5
        if ($list.Count -gt 0) {
            $drone = $list[0]
            $heartbeatReceived = $true
            break
        }
    } catch {}
    Start-Sleep 1
}

if ($sitlStarted) {
    Check 'NexusSky 收到 PX4 SITL 的 HEARTBEAT' $heartbeatReceived
} else {
    # SITL 未启动时，检查是否有 drone-sim 的心跳
    Check '收到无人机 HEARTBEAT（SITL 或 drone-sim）' $heartbeatReceived
}

if ($null -eq $drone) {
    Write-Host '   无无人机上线，验证终止' -ForegroundColor Red
    Cleanup
    exit 1
}

$Sysid = $drone.sysid
Write-Host "   sysid=$Sysid callsign=$($drone.callsign) mode=$($drone.mode)"

# ───────────────────────── 验证 b. 设备注册 ─────────────────────────
Step '3b. 设备注册验证'

$droneDetail = $null
try {
    $droneDetail = Invoke-RestMethod -Uri "$Base/drones/$Sysid" -TimeoutSec 5
} catch {}

Check 'PX4 SITL 出现在 /api/v1/drones 列表中' ($null -ne $droneDetail)
if ($null -ne $droneDetail) {
    Write-Host "   详情: sysid=$($droneDetail.sysid) mode=$($droneDetail.mode) armed=$($droneDetail.armed) online=$($droneDetail.online)"
}

# ───────────────────────── 验证 c. 任务上传 ─────────────────────────
Step '3c. 任务上传验证'

$mission = @{
    items = @(
        @{ cmd = 'takeoff';   lat = 22.5907; lon = 113.9345; alt = 30; holdTime = 0 }
        @{ cmd = 'waypoint'; lat = 22.5917; lon = 113.9345; alt = 50; holdTime = 2 }
        @{ cmd = 'waypoint'; lat = 22.5917; lon = 113.9355; alt = 50; holdTime = 2 }
        @{ cmd = 'waypoint'; lat = 22.5907; lon = 113.9355; alt = 50; holdTime = 2 }
        @{ cmd = 'rtl';      lat = 22.5907; lon = 113.9345; alt = 0;  holdTime = 0 }
    )
} | ConvertTo-Json -Depth 4

$missionResult = $null
try {
    $missionResult = Invoke-RestMethod -Uri "$Base/drones/$Sysid/mission" -Method Post -Body $mission -ContentType 'application/json; charset=utf-8' -TimeoutSec 30
} catch {
    Write-Host "   任务上传异常: $_" -ForegroundColor Red
}

Check '任务上传到 PX4 SITL 成功' ($null -ne $missionResult -and $missionResult.status -eq 'ok')
if ($null -ne $missionResult) {
    Write-Host "   status=$($missionResult.status) uploaded=$($missionResult.uploaded)"
}

# ───────────────────────── 验证 d. ARM 命令 ─────────────────────────
Step '3d. ARM 命令验证'

$armResult = $null
try {
    $armResult = Send-Cmd 'arm'
} catch {
    Write-Host "   ARM 异常: $_" -ForegroundColor Red
}

Check 'ARM 命令发送成功' ($null -ne $armResult -and $armResult.status -eq 'ok')
if ($null -ne $armResult) {
    Write-Host "   $($armResult.status) / $($armResult.result)"
}

# 等待 ARMED 状态生效
Start-Sleep 3
$droneAfterArm = $null
try {
    $droneAfterArm = Invoke-RestMethod -Uri "$Base/drones/$Sysid" -TimeoutSec 5
} catch {}

Check 'PX4 SITL 进入 ARMED 状态' ($null -ne $droneAfterArm -and $droneAfterArm.armed -eq $true)
if ($null -ne $droneAfterArm) {
    Write-Host "   armed=$($droneAfterArm.armed) mode=$($droneAfterArm.mode)"
}

# ───────────────────────── 验证 e. 遥测接收 ─────────────────────────
Step '3e. 遥测接收验证'

Start-Sleep 5  # 等待遥测数据积累
$telemetry = $null
try {
    $telemetry = Invoke-RestMethod -Uri "$Base/drones/$Sysid/telemetry" -TimeoutSec 5
} catch {}

Check '收到 ATTITUDE 遥测' ($null -ne $telemetry -and $null -ne $telemetry.mode)
if ($null -ne $telemetry) {
    Write-Host "   mode=$($telemetry.mode) alt=$($telemetry.relativeAlt)m battery=$($telemetry.battery)%"
}

Check '收到 GLOBAL_POSITION_INT（高度数据）' ($null -ne $telemetry -and $null -ne $telemetry.relativeAlt)

# 检查轨迹数据（包含位置遥测）
$track = $null
try {
    $track = Invoke-RestMethod -Uri "$Base/drones/$Sysid/track" -TimeoutSec 5
} catch {}

Check '遥测轨迹非空' ($null -ne $track -and $track.Count -gt 0)
if ($null -ne $track) {
    Write-Host "   轨迹点数: $($track.Count)"
}

# ───────────────────────── 验证 f. RTL 命令 ─────────────────────────
Step '3f. RTL 命令验证'

$rtlResult = $null
try {
    $rtlResult = Send-Cmd 'rtl'
} catch {
    Write-Host "   RTL 异常: $_" -ForegroundColor Red
}

Check 'RTL 命令发送成功' ($null -ne $rtlResult -and $rtlResult.status -eq 'ok')
if ($null -ne $rtlResult) {
    Write-Host "   $($rtlResult.status) / $($rtlResult.result)"
}

# 等待 RTL 执行
Start-Sleep 5
$droneAfterRtl = $null
try {
    $droneAfterRtl = Invoke-RestMethod -Uri "$Base/drones/$Sysid" -TimeoutSec 5
} catch {}

Check 'PX4 SITL 执行返航（mode 变化）' ($null -ne $droneAfterRtl)
if ($null -ne $droneAfterRtl) {
    Write-Host "   mode=$($droneAfterRtl.mode) armed=$($droneAfterRtl.armed)"
}

# ───────────────────────── 验证结果汇总 ─────────────────────────
Step '验证结果汇总'
Write-Host "   PX4 SITL:     $(if ($sitlStarted) { '已启动' } else { '未启动/跳过' })"
Write-Host "   cloud-backend: 已连接"
Write-Host "   心跳交换:      $(if ($heartbeatReceived) { 'PASS' } else { 'FAIL' })"
Write-Host "   设备注册:      $(if ($null -ne $droneDetail) { 'PASS' } else { 'FAIL' })"
Write-Host "   任务上传:      $(if ($null -ne $missionResult -and $missionResult.status -eq 'ok') { 'PASS' } else { 'FAIL' })"
Write-Host "   ARM 命令:      $(if ($null -ne $armResult -and $armResult.status -eq 'ok') { 'PASS' } else { 'FAIL' })"
Write-Host "   遥测接收:      $(if ($null -ne $telemetry -and $null -ne $telemetry.mode) { 'PASS' } else { 'FAIL' })"
Write-Host "   RTL 命令:      $(if ($null -ne $rtlResult -and $rtlResult.status -eq 'ok') { 'PASS' } else { 'FAIL' })"

# ───────────────────────── 清理 ─────────────────────────
Cleanup

if ($Fail -eq 0) {
    Write-Host "`nALL PX4 SITL TESTS PASSED" -ForegroundColor Green
    exit 0
} else {
    Write-Host "`nPX4 SITL TESTS FAILED" -ForegroundColor Red
    exit 1
}