@echo off
setlocal
chcp 65001 >nul
title ZD1 PC Transcode
set "EXTRA="
if "%~1"=="" (
  echo.
  echo  1^) 選んだ録画を1件だけ変換
  echo  2^) 変換候補を連続処理（新しい録画も監視）
  echo  3^) 連続処理してMP4をPCに保存（アップロードしない）
  echo.
  choice /c 123 /n /m "選択 [1/2/3]: "
  if errorlevel 3 (
    set "EXTRA=-Continuous -NoUpload"
  ) else if errorlevel 2 (
    set "EXTRA=-Continuous"
  )
)
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0zd1-pc-transcode.ps1" %EXTRA% %*
set "RC=%ERRORLEVEL%"
if "%~1"=="" (
  echo.
  pause
)
exit /b %RC%
