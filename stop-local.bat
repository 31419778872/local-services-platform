@echo off
setlocal
for %%P in (8083 8084 6380) do (
  for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":%%P " ^| findstr "LISTENING"') do (
    taskkill /F /PID %%a >nul 2>&1
    echo stopped port %%P PID %%a
  )
)
echo done
pause
