@echo off
chcp 65001 >nul
cd /d "%~dp0"

where java >nul 2>nul
if errorlevel 1 (
  echo Java не найдена.
  echo Установите её командой: winget install EclipseAdoptium.Temurin.21.JDK
  echo Потом закройте это окно, откройте новое и запустите build.bat снова.
  pause
  exit /b 1
)

if not exist ".maven\apache-maven-3.9.9\bin\mvn.cmd" (
  echo Скачиваю Maven, подождите...
  powershell -NoProfile -Command "New-Item -ItemType Directory -Force .maven | Out-Null; Invoke-WebRequest 'https://archive.apache.org/dist/maven/maven-3/3.9.9/binaries/apache-maven-3.9.9-bin.zip' -OutFile .maven\maven.zip; Expand-Archive .maven\maven.zip -DestinationPath .maven -Force"
)

echo Собираю плагин...
call ".maven\apache-maven-3.9.9\bin\mvn.cmd" -q package
if errorlevel 1 (
  echo.
  echo Ошибка сборки. Сделайте фото или скопируйте текст ошибки выше.
  pause
  exit /b 1
)

echo.
echo Готово! Плагин: target\GuardCore-1.0.0.jar
pause
