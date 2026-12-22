#!/bin/bash

# Data Model Governance - Linux/macOS Startup Script
# export JAVA_HOME=/data/usershare/opt/jdk1.8.0_481
# export PATH=$JAVA_HOME/bin:$PATH
# For manually extracted deployment package

echo "=========================================="
echo "Data Model Governance Software - Starting"
echo "=========================================="

# Get script directory and go to parent directory
cd "$(dirname "$0")/.."

# ZIP 部署不保留执行位：dmg-cpp 引擎二进制统一兜底 chmod（双平台布局 bin/linux、bin/windows）
if [ -d "DataModelGov-cpp/bin" ]; then
    find DataModelGov-cpp/bin -maxdepth 2 -type f \( \
        -name "dmg-server*" -o -name "dmg-worker*" -o -name "libgtess_*.so" \) \
        -exec chmod +x {} + 2>/dev/null || true
fi

# 启动前清理残留引擎：上次 Java 异常退出(kill -9/断电)时 @PreDestroy 未执行，
# dmg-server 会占住 18080 端口导致新实例 bind 失败；dmg-worker 是独立进程，需单独清理。
if [ -d "DataModelGov-cpp/bin" ]; then
    if pgrep -x dmg-server > /dev/null 2>&1 || pgrep -x dmg-worker > /dev/null 2>&1; then
        echo "Stopping stale dmg-server/dmg-worker from previous run..."
        pkill -x dmg-worker 2>/dev/null || true
        pkill -x dmg-server 2>/dev/null || true
        sleep 1
    fi
fi

# Check application JAR
APP_JAR="app/datamodelgov-server-1.0.0.jar"
if [ ! -f "$APP_JAR" ]; then
    echo "ERROR: Application JAR file not found at $APP_JAR"
    echo "Please ensure you have extracted the deployment package correctly"
    exit 1
fi

echo "Found application JAR: $APP_JAR"

# Check Java environment - prioritize Linux JDK
# ZIP 部署不保留执行位：JDK 二进制统一兜底 chmod 后再探测
if [ -d "jdk-linux" ]; then
    find jdk-linux -type f -exec chmod +x {} + 2>/dev/null || true
fi
if [ -x "jdk-linux/bin/java" ]; then
    echo "Testing embedded Linux JDK..."
    if ./jdk-linux/bin/java -version > /dev/null 2>&1; then
        echo "Using embedded Linux JDK"
        JAVA_CMD="./jdk-linux/bin/java"
        # Set JDK home to fix library path issues
        export JAVA_HOME="$(pwd)/jdk-linux"
        export PATH="$JAVA_HOME/bin:$PATH"
    else
        echo "NOTE: Linux JDK test failed, using system Java"
        if ! command -v java &> /dev/null; then
            echo "ERROR: Java environment not found"
            echo "Please ensure Java 8+ is installed or JDK directory exists"
            exit 1
        fi
        JAVA_CMD="java"
    fi
else
    echo "NOTE: No Linux JDK found, using system Java"
    echo "For production deployment, please ensure the package includes the JDK"
    if ! command -v java &> /dev/null; then
        echo "ERROR: Java environment not found"
        echo "Please ensure Java 8+ is installed"
        exit 1
    fi
    JAVA_CMD="java"
fi

# Set Java options
JAVA_OPTS="-Xmx2g -Xms1g -XX:+UseG1GC -XX:+UseStringDeduplication -Djava.library.path=jdk-linux/lib"

# Check for config directory
if [ -f "config/application.yml" ]; then
    CONFIG_PATH="config/application.yml"
    echo "Using config: $CONFIG_PATH"
elif [ -f "config/application.yaml" ]; then
    CONFIG_PATH="config/application.yaml"
    echo "Using config: $CONFIG_PATH"
elif [ -f "config/application.properties" ]; then
    CONFIG_PATH="config/application.properties"
    echo "Using config: $CONFIG_PATH"
else
    echo "WARNING: No configuration file found, using defaults"
    CONFIG_PATH=""
fi

# Start application
echo ""
echo "Starting Data Model Governance..."
echo "Java command: $JAVA_CMD"
echo "Java options: $JAVA_OPTS"
[ -n "$CONFIG_PATH" ] && echo "Config file: $CONFIG_PATH"
echo ""

# Create logs directory if not exists
mkdir -p logs

# Start application with nohup
if [ -n "$CONFIG_PATH" ]; then
    nohup $JAVA_CMD $JAVA_OPTS -jar "$APP_JAR" --spring.config.location="$CONFIG_PATH" --spring.profiles.active=standalone > logs/application.log 2>&1 &
else
    nohup $JAVA_CMD $JAVA_OPTS -jar "$APP_JAR" --spring.profiles.active=standalone > logs/application.log 2>&1 &
fi

APP_PID=$!

# Check if application started successfully
if [ $? -eq 0 ]; then
    echo ""
    echo "Application started successfully in background!"
    echo "Application PID: $APP_PID"
    echo "Access application at: http://localhost:8080"
    echo "Log file: logs/application.log"
    echo "To stop application, run: kill $APP_PID"
else
    echo ""
    echo "ERROR: Application failed to start"
    echo "Please check logs/application.log for error messages"
    exit 1
fi
