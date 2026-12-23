<#
.SYNOPSIS
    为 JMeter 压测计划批量准备登录 token 与 userId。

.DESCRIPTION
    针对本项目每个 JMeter 测试计划所需的三份 CSV：
      - tokens-common.csv     通用登录态（/user/me、/voucher/list 用）
      - tokens-seckill-a.csv  秒杀日常场景（TG08-seckill-normal）
      - tokens-seckill-b.csv  秒杀瞬时冲击场景（TG09-seckill-burst）

    流程：POST /user/code?phone=手机号 -> 从 Redis db1 读取 login:code:{phone}
          -> POST /user/login 拿到 token -> GET /user/me 取 userId -> 写入 CSV（token,userId）。
    注意：验证码只有 2 分钟有效期，脚本逐个手机号立即换取；不存在的手机号会在首次登录时自动注册新用户。

.PARAMETER BaseUrl
    应用地址。单实例：http://localhost:8083；本机 Nginx：http://localhost:8088；
    云服务器 Nginx：http://47.111.158.57（配合 -RemoteSsh 查询服务器 Redis 验证码）。

.PARAMETER CommonCount / SeckillACount / SeckillBCount
    三类 CSV 分别生成多少用户，默认 20 / 10 / 50（共 80 个唯一用户）。

.PARAMETER StartPhone
    起始手机号（11 位，需满足项目手机号正则），默认 13800000001，连续递增。

.PARAMETER OutDir
    CSV 输出目录，默认脚本所在目录 tools/perf。生成文件已加入 .gitignore，不会提交。

.PARAMETER RedisCli / RedisPort / RedisDb
    本地查询验证码所用 redis-cli 路径与端口/库号，默认 6380 / db1。

.PARAMETER RemoteSsh / SshKeyFile
    压测云服务器时通过 SSH 到服务器执行 docker exec 查询验证码，
    例如：-RemoteSsh root@47.111.158.57 -SshKeyFile D:\java.pem

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\perf\gen-tokens.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\perf\gen-tokens.ps1 -BaseUrl http://47.111.158.57 -RemoteSsh root@47.111.158.57 -SshKeyFile D:\java.pem
#>
param(
    [string]$BaseUrl = "http://localhost:8083",
    [int]$CommonCount = 20,
    [int]$SeckillACount = 10,
    [int]$SeckillBCount = 50,
    [long]$StartPhone = 13800000001,
    [string]$OutDir = $PSScriptRoot,
    [string]$RedisCli = "D:\Redis-6.2.10-Windows-x64-msys2\redis-cli.exe",
    [int]$RedisPort = 6380,
    [int]$RedisDb = 1,
    [string]$RemoteSsh = "",
    [string]$SshKeyFile = ""
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

# 与 RegexPatterns.PHONE_REGEX 保持一致
$PhoneRegex = '^1([38][0-9]|4[579]|5[0-3,5-9]|6[6]|7[0135678]|9[89])\d{8}$'

function Get-LoginCode {
    param([string]$Phone)
    if ($RemoteSsh) {
        $sshArgs = @("-o", "BatchMode=yes", "-o", "ConnectTimeout=10")
        if ($SshKeyFile) { $sshArgs += @("-i", $SshKeyFile) }
        $sshArgs += $RemoteSsh
        $sshArgs += "docker exec farm-groupbuy-redis redis-cli -n $RedisDb --raw GET login:code:$Phone"
        $out = & ssh @sshArgs 2>$null
    } else {
        $out = & $RedisCli -p $RedisPort -n $RedisDb --raw GET "login:code:$Phone" 2>$null
    }
    $line = $out | Where-Object { $_ -and $_.ToString().Trim() } | Select-Object -Last 1
    if ($null -eq $line) { return "" }
    return $line.ToString().Trim()
}

function Write-TokenCsv {
    param([string]$Path, [object[]]$Rows)
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add("token,userId")
    foreach ($r in $Rows) {
        $lines.Add("$($r.token),$($r.userId)")
    }
    [IO.File]::WriteAllLines($Path, $lines.ToArray(), (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ("  {0}  ({1} 行)" -f $Path, $Rows.Count)
}

$total = $CommonCount + $SeckillACount + $SeckillBCount
if ($total -le 0) { throw "生成用户数必须大于 0" }
if (-not $RemoteSsh -and -not (Test-Path $RedisCli)) {
    throw "找不到 redis-cli：$RedisCli。请用 -RedisCli 指定路径，或通过 -RemoteSsh root@host -SshKeyFile xxx.pem 查询服务器 Redis 中的验证码。"
}
if (-not (Test-Path $OutDir)) {
    New-Item -ItemType Directory -Path $OutDir | Out-Null
}

$base = $BaseUrl.TrimEnd('/')
Write-Host "== 生成登录态：base=$base 用户数=$total (common=$CommonCount, seckillA=$SeckillACount, seckillB=$SeckillBCount) =="

$records = New-Object System.Collections.ArrayList
for ($i = 0; $i -lt $total; $i++) {
    $phone = [string]($StartPhone + $i)
    if ($phone -notmatch $PhoneRegex) {
        throw "手机号 $phone 不满足项目校验正则，请调整 -StartPhone（常用合法号段：138/139/150/151/158/186/188 等）"
    }

    # 1. 触发发送验证码（只写 Redis，不真实发短信）
    $codeResp = Invoke-RestMethod -Method Post -Uri "$base/user/code?phone=$phone" -TimeoutSec 15
    if (-not $codeResp.success) {
        throw "发送验证码失败 phone=$phone：$($codeResp.errorMsg)"
    }

    # 2. 从 Redis db1 读取验证码
    $code = Get-LoginCode -Phone $phone
    if ($code -notmatch '^[0-9a-zA-Z]{6}$') {
        throw "读取验证码失败 phone=$phone（返回：'$code'），请确认 Redis 端口/库号（默认 6380 / db1）"
    }

    # 3. 登录换取 token
    $loginBody = @{ phone = $phone; code = $code } | ConvertTo-Json -Compress
    $loginResp = Invoke-RestMethod -Method Post -Uri "$base/user/login" -ContentType "application/json" -Body $loginBody -TimeoutSec 15
    if (-not $loginResp.success) {
        throw "登录失败 phone=$phone：$($loginResp.errorMsg)"
    }
    $token = [string]$loginResp.data

    # 4. 用 token 查询当前用户，取 userId 写入 CSV
    $meResp = Invoke-RestMethod -Method Get -Uri "$base/user/me" -Headers @{ authorization = $token } -TimeoutSec 15
    if (-not $meResp.success -or $null -eq $meResp.data) {
        throw "查询 /user/me 失败 phone=$phone，token 未被识别"
    }
    $userId = $meResp.data.id

    [void]$records.Add([pscustomobject]@{ token = $token; userId = $userId })
    Write-Host ("[{0}/{1}] {2} -> userId={3}" -f ($i + 1), $total, $phone, $userId)
}

$commonRows = @($records | Select-Object -First $CommonCount)
$seckillARows = @($records | Select-Object -Skip $CommonCount -First $SeckillACount)
$seckillBRows = @($records | Select-Object -Skip ($CommonCount + $SeckillACount))

Write-Host "写入 CSV："
if ($commonRows.Count -gt 0) { Write-TokenCsv -Path (Join-Path $OutDir "tokens-common.csv") -Rows $commonRows }
if ($seckillARows.Count -gt 0) { Write-TokenCsv -Path (Join-Path $OutDir "tokens-seckill-a.csv") -Rows $seckillARows }
if ($seckillBRows.Count -gt 0) { Write-TokenCsv -Path (Join-Path $OutDir "tokens-seckill-b.csv") -Rows $seckillBRows }

Write-Host ""
Write-Host "完成。示例（压 8083 单实例 / 压 Nginx 80 或 8088 时改 -Jhost、-Jport）："
Write-Host "  jmeter -n -t tools/perf/perf-read.jmx    -Jhost=localhost -Jport=8083 -l tools/perf/read-result.jtl"
Write-Host "  jmeter -n -t tools/perf/perf-seckill.jmx -Jhost=localhost -Jport=8083 -JvoucherId=102 -l tools/perf/seckill-result.jtl"
