param(
    [string]$Url = "http://localhost:8081/shop/1",
    [int]$Threads = 8,
    [int]$PerThread = 300,
    [int]$Warmup = 100,
    [string]$RedisCli = "D:\Redis-6.2.10-Windows-x64-msys2\redis-cli.exe"
)

function Get-GetCalls {
    $line = (& $RedisCli info commandstats | Select-String "cmdstat_get:calls=")
    if (-not $line) { return 0 }
    return [int](($line[0].Line -split "calls=")[1].Split(",")[0])
}

$before = Get-GetCalls
Write-Host "== benchmark start: url=$Url threads=$Threads perThread=$PerThread warmup=$Warmup =="
java tools\ShopBench.java $Url $Threads $PerThread $Warmup
$after = Get-GetCalls
Write-Host "redis_get_before=$before"
Write-Host "redis_get_after=$after"
Write-Host "redis_get_increment=$($after - $before)"
