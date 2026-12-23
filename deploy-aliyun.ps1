param(
    [string]$Server = "47.111.158.57",
    [string]$User = "root",
    [int]$SshPort = 22,
    [string]$RemoteDir = "/opt/farm-groupbuy",
    [string]$KeyFile = "",
    [int]$HttpPort = 80,
    [string]$MysqlRootPassword = ""
)

$ErrorActionPreference = "Stop"
$projectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$parentDir = Split-Path -Parent $projectDir
$projectName = Split-Path -Leaf $projectDir
$archive = Join-Path $parentDir "$projectName-deploy.tar.gz"

Write-Host "[1/4] 打包项目（排除 target/logs/imgs/.idea/.git）..."
Push-Location $parentDir
try {
    & tar `
        --exclude="$projectName/target" `
        --exclude="$projectName/logs" `
        --exclude="$projectName/imgs" `
        --exclude="$projectName/.idea" `
        --exclude="$projectName/.git" `
        -czf $archive $projectName
    if ($LASTEXITCODE -ne 0) { throw "打包失败（需要 Windows 自带 tar 命令）" }
} finally {
    Pop-Location
}

$sshArgs = @("-p", "$SshPort", "-o", "StrictHostKeyChecking=accept-new")
$scpArgs = @("-P", "$SshPort", "-o", "StrictHostKeyChecking=accept-new")
if ($KeyFile) {
    $sshArgs += @("-i", $KeyFile)
    $scpArgs += @("-i", $KeyFile)
}

Write-Host "[2/4] 上传到 ${User}@${Server}（如为密码登录会提示输入密码）..."
& scp @scpArgs $archive "${User}@${Server}:/tmp/farm-groupbuy-deploy.tar.gz"
if ($LASTEXITCODE -ne 0) { throw "上传失败" }

Write-Host "[3/4] 远程解压并一键部署..."
$envPrefix = "HTTP_PORT=$HttpPort "
if ($MysqlRootPassword) {
    $escapedPwd = $MysqlRootPassword -replace "'", "'\''"
    $envPrefix += "MYSQL_ROOT_PASSWORD='$escapedPwd' "
}
$remoteCmd = "mkdir -p $RemoteDir && tar -xzf /tmp/farm-groupbuy-deploy.tar.gz -C $RemoteDir --strip-components=1 && cd $RemoteDir && chmod +x deploy-cloud.sh && ${envPrefix}bash deploy-cloud.sh"
& ssh @sshArgs "${User}@${Server}" $remoteCmd
if ($LASTEXITCODE -ne 0) { throw "远程部署失败，请查看上方输出" }

Write-Host "[4/4] 完成：http://${Server}:${HttpPort}/"
