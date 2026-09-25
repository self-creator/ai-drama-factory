#Requires -Version 5.1
<#
  一键启动 / 停止：AI 短剧工厂（真实模型层 = 硅基流动 SiliconFlow）

  .\start-silflow.ps1 -Key sk-xxxx    # 首次：校验通过后记住 Key，并起后端 + 前端
  .\start-silflow.ps1                 # 以后直接跑；已在运行的服务会自动复用，不会重复启动
  .\start-silflow.ps1 -FrontendOnly   # 只补起前端（后端已经在跑时用）
  .\start-silflow.ps1 -Stop           # 停止前后台
  .\start-silflow.ps1 -VideoTimeoutMin 45   # 视频排队很久时放宽单段上限（默认 30 分钟）

  访问：http://127.0.0.1:5173   ← 用 IP，不要用 localhost
  日志：.run\backend.log / .run\frontend.log / .run\status.txt

  说明：
  - Key 明文存在 .silflow-key，并以 JVM 参数 -Ddrama.model.silflow.api-key 传给后端
    （不依赖环境变量继承）。本机自用，别把这个文件外传。
  - node / java 都按绝对路径查找，不要求它们在 PATH 上。
#>
[CmdletBinding()]
param(
    [string]$Key,
    [switch]$Stop,
    [switch]$FrontendOnly,
    [int]$BackendPort = 8080,
    [int]$FrontendPort = 5173,
    # 视频（Wan2.2 图生视频）单段轮询上限，分钟。硅基流动高峰期排队会超过 15 分钟，
    # 默认 15 分钟曾导致 VIDEO 阶段整体超时失败 ⇒ 这里放宽到 30。
    [int]$VideoTimeoutMin = 30
)

$ProgressPreference = 'SilentlyContinue'

$Root      = $PSScriptRoot
$ServerDir = Join-Path $Root 'drama-server'
$Jar       = Join-Path $ServerDir 'target\drama-server-1.0.0.jar'
$Ffmpeg    = Join-Path $Root '.tools\ffmpeg\ffmpeg.exe'
$FrontDir  = Join-Path (Split-Path $Root -Parent) 'ai-drama-frontend'
$RunDir    = Join-Path $Root '.run'
$KeyFile   = Join-Path $Root '.silflow-key'

function Say  ($m) { Write-Host $m }
function Good ($m) { Write-Host $m -ForegroundColor Green }
function Warn ($m) { Write-Host $m -ForegroundColor Yellow }
function Bad  ($m) { Write-Host $m -ForegroundColor Red }

# 返回 HTTP 状态码；连不上返回 0
function Probe($url) {
    try {
        return [int](Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 3).StatusCode
    } catch {
        if ($_.Exception.Response) { return [int]$_.Exception.Response.StatusCode }
        return 0
    }
}

# 先找候选绝对路径，再退回 PATH
function Resolve-Exe {
    param([string]$Name, [string[]]$Candidates)
    foreach ($c in $Candidates) { if ($c -and (Test-Path $c)) { return $c } }
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source) { return $cmd.Source }
    return $null
}

# ---------- 停止 ----------
if ($Stop) {
    foreach ($n in 'backend', 'frontend') {
        $pf = Join-Path $RunDir "$n.pid"
        if (Test-Path $pf) {
            $procId = (Get-Content $pf -Raw).Trim()
            if ($procId) {
                try {
                    Stop-Process -Id ([int]$procId) -Force -ErrorAction Stop
                    Say "已停止 $n (pid $procId)"
                } catch {
                    Warn "停止 $n 失败（可能已自行退出）：$($_.Exception.Message)"
                }
            }
            Remove-Item $pf -Force -ErrorAction SilentlyContinue
        } else {
            Warn "没有 $n 的 pid 记录（可能没在运行）"
        }
    }
    Say "（插件 jar 与数据库不受影响）"
    exit 0
}

# ---------- 可执行文件候选 ----------
$javaCand = @()
if ($env:JAVA_HOME) { $javaCand += (Join-Path $env:JAVA_HOME 'bin\java.exe') }
foreach ($base in @('C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java', 'C:\Program Files\Microsoft')) {
    if (Test-Path $base) {
        $javaCand += (Get-ChildItem $base -Directory -ErrorAction SilentlyContinue |
                      Sort-Object Name -Descending |
                      ForEach-Object { Join-Path $_.FullName 'bin\java.exe' })
    }
}

$nodeCand = @(
    'C:\Program Files\nodejs\node.exe',
    'C:\Program Files (x86)\nodejs\node.exe',
    (Join-Path $env:LOCALAPPDATA 'Programs\nodejs\node.exe')
)
$wbNodeRoot = Join-Path $env:USERPROFILE '.workbuddy\binaries\node\versions'
if (Test-Path $wbNodeRoot) {
    $nodeCand += (Get-ChildItem $wbNodeRoot -Directory -ErrorAction SilentlyContinue |
                  Sort-Object Name -Descending |
                  ForEach-Object { Join-Path $_.FullName 'node.exe' })
}

# ---------- Key ----------
if ($Key) {
    $Key = $Key.Trim()
} elseif (Test-Path $KeyFile) {
    $Key = (Get-Content $KeyFile -Raw).Trim()
} elseif ($env:SILFLOW_API_KEY) {
    $Key = $env:SILFLOW_API_KEY.Trim()
}

if ($Key -and $Key -like 'sk-sk-*') {
    Warn "！检测到 Key 前缀重复（$($Key.Substring(0, [Math]::Min(8, $Key.Length)))...），已自动去掉多余的 sk-"
    $Key = $Key.Substring(3).Trim()
}

$KeyOk = $false
if (-not $FrontendOnly) {
    if (-not $Key) {
        Warn "缺少 API Key。首次这样跑："
        Warn "  .\start-silflow.ps1 -Key sk-你的密钥"
        Warn "（密钥在 https://cloud.siliconflow.cn/account/ak 创建）"
        exit 1
    }
    # 先验 Key，避免"服务起来了但一跑产线全是 401"
    $code = 0
    try {
        $r = Invoke-WebRequest -Uri 'https://api.siliconflow.cn/v1/models' -UseBasicParsing `
                -TimeoutSec 20 -Headers @{ Authorization = "Bearer $Key" }
        $code = [int]$r.StatusCode
    } catch {
        if ($_.Exception.Response) { $code = [int]$_.Exception.Response.StatusCode }
    }
    if ($code -eq 200) {
        $KeyOk = $true
        Good "Key 校验通过（HTTP 200）"
        Set-Content -Path $KeyFile -Value $Key -NoNewline -Encoding ASCII
    } else {
        Warn "！Key 校验未通过（HTTP $code）—— 服务照常启动，但真实生成会失败"
        Warn "  到 https://cloud.siliconflow.cn/account/ak 重新复制完整 Key，然后："
        Warn "  .\start-silflow.ps1 -Stop ; .\start-silflow.ps1 -Key sk-新密钥"
    }
    $env:SILFLOW_API_KEY = $Key   # 双保险
}

# ---------- 准备 ----------
New-Item -ItemType Directory -Force -Path $RunDir | Out-Null
$BackendUrl  = "http://127.0.0.1:$BackendPort"
$FrontendUrl = "http://127.0.0.1:$FrontendPort"
$beState = 'skipped'; $bePid = ''
$feState = 'skipped'; $fePid = ''

# ---------- 后端 ----------
if ($FrontendOnly) {
    Say "（-FrontendOnly：跳过后端）"
} elseif ((Probe "$BackendUrl/api/auth/me") -ne 0) {
    $beState = 'reused'
    Say "后端已在运行，直接复用（不用重启）"
} else {
    if (-not (Test-Path $Jar))    { Bad "找不到后端 jar：$Jar"; Bad "先执行：mvn clean package -DskipTests"; exit 1 }
    if (-not (Test-Path $Ffmpeg)) { Bad "找不到 ffmpeg：$Ffmpeg"; Bad "真实模式合成成片必需（没有它会在最后一道工序 COMPOSE 失败）"; exit 1 }

    $Java = Resolve-Exe -Name 'java' -Candidates $javaCand
    if (-not $Java) { Bad "找不到 java。请安装 JDK 21，或把 java 加入 PATH。"; exit 1 }

    Say "启动后端：$Java"
    # 双保险：插件侧除 System property 外也认这几个环境变量
    $env:FFMPEG_PATH = $Ffmpeg
    $env:SILFLOW_VIDEO_TIMEOUT_MIN = "$VideoTimeoutMin"
    $beArgs = @(
        '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
        "-Ddrama.model.silflow.api-key=$Key",
        # ⚠ 这三个键必须走 -D（System property），不能写 --key=value：
        #   插件里 SilFlow.cfg 读的是 System.getProperty/getenv，
        #   而 --key=value 只进 Spring 的 Environment ⇒ 插件读不到，会被静默忽略（不报错！）。
        "-Ddrama.model.ffmpeg-path=$Ffmpeg",
        "-Ddrama.model.silflow.video-timeout-min=$VideoTimeoutMin",
        '-jar', 'target\drama-server-1.0.0.jar',
        "--server.port=$BackendPort", '--server.address=127.0.0.1',
        # 这两个走 Spring 的 @Value，--key=value 才是对的
        '--drama.model.provider=silflow',
        '--drama.pipeline.lipsync-enabled=false'
    )
    try {
        $p = Start-Process -FilePath $Java -ArgumentList $beArgs -WorkingDirectory $ServerDir -PassThru `
                -WindowStyle Hidden -RedirectStandardOutput "$RunDir\backend.log" -RedirectStandardError "$RunDir\backend.err"
        $bePid = $p.Id
        $bePid | Set-Content "$RunDir\backend.pid"
    } catch {
        Bad "启动后端失败：$($_.Exception.Message)"
        exit 1
    }

    $ok = $false
    for ($i = 1; $i -le 90; $i++) {
        if ((Probe "$BackendUrl/api/auth/me") -ne 0) { $ok = $true; Good "后端就绪（${i}s，pid $bePid）"; break }
        Start-Sleep -Seconds 1
    }
    if ($ok) { $beState = 'started' } else { $beState = 'failed'; Bad "后端 90s 未就绪 —— 看 $RunDir\backend.log" }
}

# ---------- 前端 ----------
if ((Probe "$FrontendUrl/") -eq 200) {
    $feState = 'reused'
    Say "前端已在运行，直接复用"
} else {
    $vite = Join-Path $FrontDir 'node_modules\vite\bin\vite.js'
    if (-not (Test-Path $vite)) { Bad "前端依赖缺失：$vite"; Bad "先执行：cd $FrontDir ; npm install"; exit 1 }

    $Node = Resolve-Exe -Name 'node' -Candidates $nodeCand
    if (-not $Node) { Bad "找不到 node。请安装 Node.js，或把 node 加入 PATH。"; exit 1 }

    Say "启动前端：$Node"
    try {
        $p = Start-Process -FilePath $Node `
                -ArgumentList @('node_modules\vite\bin\vite.js', '--port', "$FrontendPort", '--strictPort', '--host', '127.0.0.1') `
                -WorkingDirectory $FrontDir -PassThru -WindowStyle Hidden `
                -RedirectStandardOutput "$RunDir\frontend.log" -RedirectStandardError "$RunDir\frontend.err"
        $fePid = $p.Id
        $fePid | Set-Content "$RunDir\frontend.pid"
    } catch {
        Bad "启动前端失败：$($_.Exception.Message)"
        exit 1
    }

    $ok = $false
    for ($i = 1; $i -le 60; $i++) {
        if ((Probe "$FrontendUrl/") -eq 200) { $ok = $true; Good "前端就绪（${i}s，pid $fePid）"; break }
        Start-Sleep -Seconds 1
    }
    if ($ok) { $feState = 'started' } else {
        $feState = 'failed'
        Bad "前端 60s 未就绪 —— 看 $RunDir\frontend.log"
        if (Test-Path "$RunDir\frontend.err") {
            Get-Content "$RunDir\frontend.err" -Tail 6 | ForEach-Object { Bad ("  " + $_) }
        }
    }
}

# ---------- 自检 ----------
Say ""
Say "---- 自检（后端模型层） ----"
if (Test-Path "$RunDir\backend.log") {
    $hits = Select-String -Path "$RunDir\backend.log" -Pattern '模型层已切换|RealModelPlugin 已启动' -ErrorAction SilentlyContinue |
            Select-Object -Last 2
    if ($hits) { foreach ($h in $hits) { Say ("  " + $h.Line.Trim()) } }
    else { Warn "  日志里还没有模型层切换记录（后端可能还在启动中）" }
}

@(
    "后端 $BackendUrl  $beState  pid=$bePid",
    "前端 $FrontendUrl  $feState  pid=$fePid",
    "Key  校验=$(if ($KeyOk) { 'HTTP 200 通过' } else { '未通过 / 未校验' })",
    "时间 $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
) | Set-Content "$RunDir\status.txt" -Encoding UTF8

# ---------- 结果 ----------
Say ""
if ($feState -eq 'failed') {
    Bad "前端没起来，看 $RunDir\frontend.log 和 $RunDir\frontend.err"
} else {
    Good "就绪 >>> 浏览器打开  $FrontendUrl"
    Say  "（用 127.0.0.1，不要用 localhost —— 某些环境 localhost 会解析到 IPv6 ::1 而连不上）"
}
Say  "停止服务：  .\start-silflow.ps1 -Stop"
if ((-not $FrontendOnly) -and $beState -eq 'reused') {
    Warn "提示：改了 Key 想让它生效，需要先 .\start-silflow.ps1 -Stop 再重新启动"
}
