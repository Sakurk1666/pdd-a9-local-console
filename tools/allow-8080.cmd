@echo off
setlocal
net session >nul 2>&1
if not "%errorlevel%"=="0" (
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)
netsh advfirewall firewall delete rule name="A9 Console Gateway 8080" >nul 2>&1
netsh advfirewall firewall add rule name="A9 Console Gateway 8080" dir=in action=allow protocol=TCP localport=8080 profile=any
echo.
echo [OK] Firewall rule added: inbound TCP 8080 allowed on all profiles.
echo You can close this window now.
pause
