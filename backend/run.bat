@echo off
cd /d "%~dp0.."
java --add-modules jdk.httpserver backend\PowerCutServer.java
pause
