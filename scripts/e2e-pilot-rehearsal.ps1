# 试点整栈预演（无硬件）
#
# 目的：把已经能自动化的链路按顺序串起来跑一遍，产出一份可追溯的
# 「工程就绪证据包」。**它不是 G4 现场验收**：G4 明文要求以现场/测试环境实测为准、
# 不用仿真数据替代。本脚本只回答「代码与装配链是否还通」，并把每条证据映射到 G4，
# 同时标出哪些门必须等真机/客户现场。
#
# 覆盖：签名、UOM(uom sink)、机巢 mTLS、航线模板、缺陷工单、审批分派、Mesh、RID。
# 依赖：JDK17 + Maven、Docker（机巢 MQTT）、Redis（无则脚本临时起容器）、openssl。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-pilot-rehearsal.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-pilot-rehearsal.ps1 -SkipBuild
#   powershell -ExecutionPolicy Bypass -File scripts\e2e-pilot-rehearsal.ps1 -Suites signing,dock
# 产物：artifacts/pilot-rehearsal/<timestamp>/report.json + report.md + 各 suite 日志

param(
    [switch]$SkipBuild,
    [string[]]$Suites = @(
        'signing', 'regulator-uom', 'dock-mqtt-tls', 'route-templates',
        'defect-workorder', 'approval-dispatch', 'mesh', 'rid'
    ),
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'
# 从 bash/cmd 传参时 `a,b` 会是一个字符串；统一拆成数组，兼容 pwsh 原生数组调用。
$Suites = @($Suites | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$Root = Resolve-Path (Join-Path $PSScriptRoot '..')
$Stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
if (-not $OutDir) {
    $OutDir = Join-Path $Root "artifacts/pilot-rehearsal/$Stamp"
}
New-Item -ItemType Directory -Path $OutDir -Force | Out-Null

function Test-LocalPort([int]$Port) {
    $client = New-Object Net.Sockets.TcpClient
    try {
        $client.Connect('127.0.0.1', $Port)
        return $true
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Wait-PortsFree([int[]]$Ports, [int]$TimeoutSec = 30) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $busy = @($Ports | Where-Object { Test-LocalPort $_ })
        if ($busy.Count -eq 0) { return }
        Start-Sleep -Milliseconds 500
    }
    throw "端口在 ${TimeoutSec}s 内未释放：$($Ports -join ',')（上一 suite 进程可能未退出）"
}

function Save-Text([string]$Path, [string]$Text) {
    # 统一 UTF-8（无 BOM）；日志可能含中文/emoji，不能让默认编码决定内容。
    [IO.File]::WriteAllText($Path, $Text, (New-Object Text.UTF8Encoding($false)))
}

$Shell = if (Get-Command pwsh -ErrorAction SilentlyContinue) { 'pwsh' } else { 'powershell' }
$SuiteDefs = @(
    @{ key = 'signing'; script = 'e2e-signing.ps1'; args = @('-SkipBuild');
       g4 = @('G4-2'); coverage = 'mechanism';
       note = 'strict 签名/篡改/未签名/密钥不匹配/多机密钥/关闭兼容；不含现场丢包率' },
    @{ key = 'regulator-uom'; script = 'e2e-regulator.ps1'; args = @('-SkipBuild', '-SinkType', 'uom');
       g4 = @('G4-7'); coverage = 'mechanism';
       note = '真实 UomReportSink 对 regulator-sim；不是 CAAC 真对端' },
    @{ key = 'dock-mqtt-tls'; script = 'e2e-dock-mqtt.ps1'; args = @('-SkipBuild');
       g4 = @('G4-4'); coverage = 'mechanism';
       note = 'mTLS broker + OSD + services/services_reply；不含自动起飞/降落/舱视频' },
    @{ key = 'route-templates'; script = 'e2e-route-templates.ps1'; args = @('-SkipBuild');
       g4 = @('G4-1'); coverage = 'mechanism';
       note = '航线模板 CRUD/分配链；不是真机任务成功率' },
    @{ key = 'defect-workorder'; script = 'e2e-defect.ps1'; args = @('-SkipBuild');
       g4 = @('G4-6'); coverage = 'mechanism';
       note = '缺陷与工单状态链；不含真实缺陷标签/召回率' },
    @{ key = 'approval-dispatch'; script = 'e2e-approval-dispatch.ps1'; args = @('-SkipBuild');
       g4 = @('G4-3'); coverage = 'partial';
       note = '审批到分派路径；不含缺陷/告警→任务 p95 计时' },
    @{ key = 'mesh'; script = 'e2e-mesh.ps1'; args = @();
       g4 = @('G4-8'); coverage = 'mechanism';
       note = 'link-sim 多跳/自愈；不是现场 3 节点链路演练' },
    @{ key = 'rid'; script = 'e2e-rid.ps1'; args = @('-SkipBuild');
       g4 = @('G4-7'); coverage = 'mechanism';
       note = 'RID 广播形状/分段；不是 CAAC 真接收' }
)

$Selected = @($SuiteDefs | Where-Object { $Suites -contains $_.key })
if (-not $Selected.Count) {
    throw "没有匹配的 suite：$($Suites -join ', ')"
}
$NeedsDocker = $Selected | Where-Object { $_.key -eq 'dock-mqtt-tls' }
if ($NeedsDocker -and -not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw '机巢 mTLS suite 需要 docker（不做假 broker）'
}
if ($NeedsDocker -and -not (Get-Command openssl -ErrorAction SilentlyContinue)) {
    throw '机巢 mTLS suite 需要 openssl（自签 CA/证书）'
}

# 统一端口：避开本机常驻 e-commerce 的 18080；route/defect 的 truth 用 18083。
$EnvOverrides = @{
    'AF_REGULATOR_PORT' = '18082'
    'AF_TRUTH_PORT'     = '18083'
    'AF_BACKEND_PORT'   = '18099'
}
$OldEnv = @{}
foreach ($key in $EnvOverrides.Keys) {
    $OldEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, $EnvOverrides[$key], 'Process')
}

$RedisStarted = $false
$RedisName = 'pilot-rehearsal-redis'
$BuildLog = Join-Path $OutDir 'build.log'
# 允许用同一个 -OutDir 分批跑：已有 report.json 时保留其它 suite 的结果，只替换本次选中的。
$Rows = @()
$ExistingReport = Join-Path $OutDir 'report.json'
if (Test-Path $ExistingReport) {
    try {
        $prev = Get-Content -Raw $ExistingReport | ConvertFrom-Json
        if ($prev.suites) { $Rows = @($prev.suites) }
    } catch { Write-Warning "旧 report.json 解析失败，按新报告生成：$($_.Exception.Message)" }
}
$StartedAt = Get-Date

try {
    # ---- 预检：构建一次；Redis 没有就临时起 ----
    if (-not $SkipBuild) {
        Write-Host '== 构建全仓 jar（一次） =='
        $mvn = (Get-Command mvn -ErrorAction SilentlyContinue)
        if (-not $mvn) { throw 'mvn 不在 PATH；请先装 JDK17 + Maven，或 -SkipBuild 使用既有 jar' }
        $buildOut = Join-Path $OutDir 'build.out.log'
        $buildErr = Join-Path $OutDir 'build.err.log'
        $bp = Start-Process -FilePath $mvn.Source -ArgumentList @('-B', '-DskipTests', 'package') `
            -WorkingDirectory $Root -Wait -PassThru `
            -RedirectStandardOutput $buildOut -RedirectStandardError $buildErr
        $buildText = (Get-Content -Raw $buildOut -ErrorAction SilentlyContinue) +
            (Get-Content -Raw $buildErr -ErrorAction SilentlyContinue)
        Save-Text $BuildLog $buildText
        if ($bp.ExitCode -ne 0) { throw "mvn package 失败（exit=$($bp.ExitCode)），见 $BuildLog" }
    } else {
        Save-Text $BuildLog "跳过构建（-SkipBuild）"
    }

    if (-not (Test-LocalPort 6379)) {
        Write-Host '== 起临时 Redis（6379） =='
        docker rm -f $RedisName 2>&1 | Out-Null
        docker run -d --name $RedisName -p 127.0.0.1:6379:6379 redis:7 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { throw '临时 Redis 容器起不来' }
        $RedisStarted = $true
        for ($i = 0; $i -lt 30; $i++) {
            if (Test-LocalPort 6379) { break }
            Start-Sleep -Seconds 1
        }
    }

    # ---- 顺序跑 suite；失败也继续，最后统一判 ----
    foreach ($def in $Selected) {
        $scriptPath = Join-Path $Root (Join-Path 'scripts' $def.script)
        $logPath = Join-Path $OutDir ($def.key + '.log')
        $errPath = Join-Path $OutDir ($def.key + '.err.log')
        $row = [ordered]@{
            key = $def.key
            script = $def.script
            g4 = $def.g4
            coverage = $def.coverage
            note = $def.note
            status = 'FAIL'
            exitCode = -1
            pass = 0
            fail = 0
            durationSec = 0
            log = $logPath
        }
        $Rows = @($Rows | Where-Object { $_.key -ne $def.key })
        if (-not (Test-Path $scriptPath)) {
            $row.status = 'SKIP'
            $Rows += [pscustomobject]$row
            continue
        }
        Write-Host "== suite: $($def.key) =="
        # 上一 suite 的进程/端口可能还在退出；不等会让下一条误报 port busy。
        Wait-PortsFree @(8080, 18099, 18199) 30
        $sw = [Diagnostics.Stopwatch]::StartNew()
        try {
            $suiteArgs = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $scriptPath) + @($def.args)
            $p = Start-Process -FilePath $Shell -ArgumentList $suiteArgs `
                -WorkingDirectory $Root -Wait -PassThru `
                -RedirectStandardOutput $logPath -RedirectStandardError $errPath
            $row.exitCode = $p.ExitCode
        } catch {
            Save-Text $errPath $_.Exception.Message
            $row.exitCode = 1
        }
        $sw.Stop()
        $row.durationSec = [math]::Round($sw.Elapsed.TotalSeconds, 1)
        $stdout = Get-Content -Raw $logPath -ErrorAction SilentlyContinue
        $stderr = Get-Content -Raw $errPath -ErrorAction SilentlyContinue
        $all = "$stdout`n$stderr"
        $row.pass = ([regex]::Matches($all, '\[PASS\]|(?m)^\s*PASS:')).Count
        $row.fail = ([regex]::Matches($all, '\[FAIL\]|(?m)^\s*FAIL:')).Count
        if ($row.exitCode -eq 0 -and $row.fail -eq 0 -and $row.pass -gt 0) {
            $row.status = 'PASS'
        }
        $Rows += [pscustomobject]$row
        Write-Host ("  {0}: pass={1} fail={2} rc={3} ({4}s)" -f $row.status, $row.pass, $row.fail, $row.exitCode, $row.durationSec)
    }
} finally {
    if ($RedisStarted) {
        docker rm -f $RedisName 2>&1 | Out-Null
    }
    foreach ($key in $OldEnv.Keys) {
        [Environment]::SetEnvironmentVariable($key, $OldEnv[$key], 'Process')
    }
}

# ---- G4 映射：明确机制证据 vs 现场验收 ----
$G4 = @(
    @{ id = 'G4-1'; name = '任务执行成功率'; coverage = 'mechanism'; note = '航线模板/分派链路通；真实航班成功率需现场账本' },
    @{ id = 'G4-2'; name = '遥测连续性'; coverage = 'mechanism'; note = '签名/遥测链路通；≤2% 丢包、无 30s 黑洞需现场时间序列' },
    @{ id = 'G4-3'; name = '调度闭环'; coverage = 'partial'; note = '审批→分派路径通；缺陷/告警→任务 p95 需现场工单时间戳' },
    @{ id = 'G4-4'; name = '机巢自动架次'; coverage = 'mechanism'; note = 'mTLS/OSD/开关门通；自动开舱→起降→关舱成功率需真机巢+视频' },
    @{ id = 'G4-5'; name = '缺陷发现'; coverage = 'not-covered'; note = '需锁定样本集与人工复核标签' },
    @{ id = 'G4-6'; name = '工单闭环'; coverage = 'mechanism'; note = '缺陷/工单状态链通；100% 覆盖与可追溯需现场导出' },
    @{ id = 'G4-7'; name = 'UOM/RID'; coverage = 'mechanism'; note = 'UomReportSink + RID 形状通；CAAC 真对端成功率需测试账号' },
    @{ id = 'G4-8'; name = 'Mesh/卫星'; coverage = 'mechanism'; note = 'link-sim 多跳/自愈通；现场 3 节点/卫星切换需演练' },
    @{ id = 'G4-9'; name = '人员'; coverage = 'not-covered'; note = '需培训记录 + 实操考核（2 飞手/1 调度/1 分析）' },
    @{ id = 'G4-10'; name = '安全'; coverage = 'not-covered'; note = '需现场安全日志、near-miss 复盘；一票否决' }
)

$Report = [ordered]@{
    schemaVersion = 1
    kind = 'nexussky-pilot-rehearsal'
    generatedAt = (Get-Date).ToUniversalTime().ToString('o')
    startedAt = $StartedAt.ToUniversalTime().ToString('o')
    commit = (& git -C $Root rev-parse --short HEAD 2>$null)
    policy = '仿真预演；不是 G4 现场验收，不用仿真数据替代现场实测'
    outDir = $OutDir
    suites = $Rows
    g4 = $G4
}
$JsonPath = Join-Path $OutDir 'report.json'
Save-Text $JsonPath ($Report | ConvertTo-Json -Depth 8)

$passCount = @($Rows | Where-Object { $_.status -eq 'PASS' }).Count
$failCount = @($Rows | Where-Object { $_.status -eq 'FAIL' }).Count
$skipCount = @($Rows | Where-Object { $_.status -eq 'SKIP' }).Count

$md = New-Object Text.StringBuilder
[void]$md.AppendLine('# NexusSky 试点整栈预演报告')
[void]$md.AppendLine('')
[void]$md.AppendLine("> **性质**：$($Report.policy)。")
[void]$md.AppendLine("> 生成：$($Report.generatedAt)；commit：$($Report.commit)；目录：$OutDir")
[void]$md.AppendLine('')
[void]$md.AppendLine("**结果**：PASS $passCount / FAIL $failCount / SKIP $skipCount")
[void]$md.AppendLine('')
[void]$md.AppendLine('## Suite 结果')
[void]$md.AppendLine('')
[void]$md.AppendLine('| suite | 状态 | PASS | FAIL | 耗时 | G4 | 说明 |')
[void]$md.AppendLine('|---|---:|---:|---:|---:|---|---|')
foreach ($r in $Rows) {
    [void]$md.AppendLine("| $($r.key) | $($r.status) | $($r.pass) | $($r.fail) | $($r.durationSec)s | $($r.g4 -join ',') | $($r.note) |")
}
[void]$md.AppendLine('')
[void]$md.AppendLine('## G4 映射（只能作为机制证据）')
[void]$md.AppendLine('')
[void]$md.AppendLine('| G4 | 指标 | 预演覆盖 | 说明 |')
[void]$md.AppendLine('|---|---|---|---|')
foreach ($g in $G4) {
    [void]$md.AppendLine("| $($g.id) | $($g.name) | $($g.coverage) | $($g.note) |")
}
[void]$md.AppendLine('')
[void]$md.AppendLine('## 裁决边界')
[void]$md.AppendLine('')
[void]$md.AppendLine('- 预演全绿只说明工程装配链可用，**不能据此签署 G4 验收**。')
[void]$md.AppendLine('- G4-1/2/4/5/6/7/8 仍需现场/测试环境实测数据；G4-3 需工单时间戳；G4-9/10 需人员与安全记录。')
[void]$md.AppendLine('- 任一 suite FAIL 先修工程链；不要用更新 G4 目标值掩盖失败。')
$MdPath = Join-Path $OutDir 'report.md'
Save-Text $MdPath $md.ToString()

Write-Host ''
Write-Host "报告：$MdPath"
Write-Host "JSON：$JsonPath"
if ($failCount -gt 0 -or $passCount -eq 0) { exit 1 }
exit 0
