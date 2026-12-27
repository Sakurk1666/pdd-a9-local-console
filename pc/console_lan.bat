@echo off
chcp 65001 >nul
title A9 LAN console (PC)
cd /d "%~dp0"

set "PY="
where python >nul 2>nul && set "PY=python"
if not defined PY (
  where py >nul 2>nul && set "PY=py"
)
if not defined PY (
  echo Python 3 not found in PATH. Install it from https://www.python.org/
  pause
  exit /b 1
)

echo Using python: %PY%
echo Starting A9 LAN console (joins the camera hotspot). Keep this window open.
echo Close this window or press Ctrl+C to stop.
%PY% console.py lan %*
echo.
echo Console stopped.
pause
