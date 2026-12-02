@echo off
echo ============================================
echo   AI Schema-to-DB (Phase 1)
echo   Open in browser: http://localhost:8080
echo ============================================
echo.
cd /d "%~dp0backend"
call mvnw.cmd spring-boot:run
