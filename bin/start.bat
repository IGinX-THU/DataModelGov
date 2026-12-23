@echo off
REM 控制台代码页保持系统默认(cp936/GBK)：Win7 的 conhost 对 chcp 65001 中文渲染不完整，
REM logback CONSOLE appender 已配套固定 GBK 输出(logback-spring.xml)；logs/*.log 文件仍为 UTF-8。
setlocal enabledelayedexpansion

REM Data Model Governance - Windows Startup Script
REM For manually extracted deployment package

echo ==========================================
echo Data Model Governance Software - Starting
echo ==========================================

REM Get script directory and go to parent directory
cd /d "%~dp0.."

REM 启动前清理残留引擎：上次 Java 强杀时 @PreDestroy 未执行，dmg-server 会占住 18080
tasklist /fi "imagename eq dmg-server.exe" | find /i "dmg-server.exe" >nul 2>&1
if not errorlevel 1 (
    echo Stopping stale dmg-server/dmg-worker from previous run...
    taskkill /f /im dmg-worker.exe >nul 2>&1
    taskkill /f /im dmg-server.exe >nul 2>&1
    timeout /t 1 /nobreak >nul
)

REM Check application JAR
set APP_JAR=app\datamodelgov-server-1.0.0.jar
if not exist "%APP_JAR%" (
    echo ERROR: Application JAR file not found at %APP_JAR%
    echo Please ensure you have extracted the deployment package correctly
    pause
    exit /b 1
)

echo Found application JAR: !APP_JAR!

REM Test embedded JDK first - try Windows JDK
if exist "jdk-windows\bin\java.exe" (
    echo Testing embedded Windows JDK...
    "jdk-windows\bin\java.exe" -version >nul 2>&1
    if errorlevel 1 (
        echo NOTE: Windows JDK test failed, using system Java
        set JAVA_CMD=java
    ) else (
        echo Using embedded Windows JDK
        set "JAVA_CMD=jdk-windows\bin\java.exe"
        set "JAVA_HOME=%CD%\jdk-windows"
        set "PATH=%CD%\jdk-windows\bin;%PATH%"
    )
) else (
    echo NOTE: No Windows JDK found, using system Java
    echo For production deployment, please ensure the package includes the JDK
    java -version >nul 2>&1
    if errorlevel 1 (
        echo ERROR: Java environment not found
        echo Please ensure Java 8+ is installed
        pause
        exit /b 1
    )
    set JAVA_CMD=java
)

REM Check for config directory
set CONFIG_PATH=
if exist "config\application.yml" (
    set CONFIG_PATH=config\application.yml
    echo Using config: !CONFIG_PATH!
) else if exist "config\application.yaml" (
    set CONFIG_PATH=config\application.yaml
    echo Using config: !CONFIG_PATH!
) else if exist "config\application.properties" (
    set CONFIG_PATH=config\application.properties
    echo Using config: !CONFIG_PATH!
) else (
    echo WARNING: No configuration file found, using defaults
)

REM Create logs directory if not exists
if not exist "logs" mkdir logs

echo.
echo Starting Data Model Governance...
echo Java command: !JAVA_CMD!
echo JAR file: !APP_JAR!
if defined CONFIG_PATH echo Config file: !CONFIG_PATH!
echo.

REM Start application
REM --logging.charset.console=GBK: 生产控制台(cmd,cp936)固定 GBK,优先级高于 application.yml 的
REM logging.charset.console(开发机 yml 可设 UTF-8 配合 IDEA),脚本参数优先级高于 yml,互不影响
if defined CONFIG_PATH (
    "!JAVA_CMD!" -Dfile.encoding=UTF-8 -Xmx2g -Xms1g -XX:+UseG1GC -XX:+UseStringDeduplication -jar "!APP_JAR!" --logging.charset.console=GBK --spring.config.location=!CONFIG_PATH! --spring.profiles.active=standalone
) else (
    "!JAVA_CMD!" -Dfile.encoding=UTF-8 -Xmx2g -Xms1g -XX:+UseG1GC -XX:+UseStringDeduplication -jar "!APP_JAR!" --logging.charset.console=GBK --spring.profiles.active=standalone
)

if errorlevel 1 (
    echo.
    echo ERROR: Application failed to start
    echo Please check the error message above
    pause
    exit /b 1
) else (
    echo.
    echo Application started successfully!
    echo Access the application at: http://localhost:8080
    echo Press Ctrl+C to stop the application
)

pause
