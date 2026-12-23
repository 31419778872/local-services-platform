@echo off
setlocal
set "ROOT=%~dp0"
set "REDIS_DIR=D:\Redis-6.2.10-Windows-x64-msys2"
set "JAVA=D:\dev\tools\jdk-17.0.19+10\bin\javaw.exe"
set "JAR=%ROOT%target\farm-groupbuy-0.0.1-SNAPSHOT.jar"
set "LOGDIR=%ROOT%logs"
set "CLI=%REDIS_DIR%\redis-cli.exe"
cd /d "%ROOT%"
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

rem 1) Redis 6.2 on 6380 (6379 is the old Redis 3.2 without Stream support)
netstat -ano | findstr ":6380 " | findstr "LISTENING" >nul 2>&1
if errorlevel 1 (
  echo [1/4] starting Redis 6.2 on port 6380 ...
  start "" /min "%REDIS_DIR%\redis-server.exe" --port 6380 --bind 127.0.0.1 --protected-mode no --dir "%LOGDIR%" --logfile "%LOGDIR%\redis.log"
  timeout /t 2 /nobreak >nul
) else (
  echo [1/4] Redis 6380 already running
)

rem 2) preheat db1: seckill stock + stream group
%CLI% -p 6380 -n 1 SET seckill:stock:102 100 >nul 2>&1
%CLI% -p 6380 -n 1 SET seckill:stock:104 80 >nul 2>&1
%CLI% -p 6380 -n 1 SET seckill:stock:107 60 >nul 2>&1
%CLI% -p 6380 -n 1 SET seckill:stock:114 200 >nul 2>&1
%CLI% -p 6380 -n 1 SET seckill:stock:119 120 >nul 2>&1
%CLI% -p 6380 -n 1 XGROUP CREATE stream.orders g1 0 MKSTREAM >nul 2>&1
echo [2/4] Redis db1 preheated ^(5 stock keys + group g1^)

rem 3) two app instances: 8083 (logs\ + sentinel 8720) and 8084 (logs\8084\ + sentinel 8721)
rem    Stream consumer names are per-instance (c1-8083 / c1-8084) so each keeps its own PEL
netstat -ano | findstr ":8083 " | findstr "LISTENING" >nul 2>&1
if errorlevel 1 (
  echo [3/4] starting app 8083 ...
  start "" "%JAVA%" -Dcsp.sentinel.api.port=8720 -jar "%JAR%" --server.port=8083 --spring.redis.port=6380 --hmdp.seckill.consumer.name=c1-8083
) else (
  echo [3/4] App 8083 already running
)
netstat -ano | findstr ":8084 " | findstr "LISTENING" >nul 2>&1
if errorlevel 1 (
  if not exist "%LOGDIR%\8084" mkdir "%LOGDIR%\8084"
  echo [4/4] starting app 8084 ...
  start "" "%JAVA%" -DLOG_HOME="%LOGDIR%\8084" -Dcsp.sentinel.api.port=8721 -jar "%JAR%" --server.port=8084 --spring.redis.port=6380 --hmdp.seckill.consumer.name=c1-8084
) else (
  echo [4/4] App 8084 already running
)
timeout /t 14 /nobreak >nul

start "" http://localhost:8083/
echo.
echo Instance A: http://localhost:8083/  (logs\)
echo Instance B: http://localhost:8084/  (logs\8084\)
echo Nginx LB : http://localhost:8088/  (start nginx manually, see nginx\farm-groupbuy.conf)
echo Stop: double-click stop-local.bat
pause
