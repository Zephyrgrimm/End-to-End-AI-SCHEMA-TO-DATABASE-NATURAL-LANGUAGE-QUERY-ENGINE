@echo off
echo ============================================
echo   AI Schema-to-DB (Phase 1)
echo   Open in browser: http://localhost:8080
echo ============================================
echo.
cd /d "%~dp0backend"
start "" /b powershell -NoProfile -Command "for ($i=0; $i -lt 120; $i++) { try { (New-Object Net.Sockets.TcpClient('localhost', 8080)).Close(); Start-Process 'http://localhost:8080'; break } catch { Start-Sleep -Milliseconds 500 } }"
call mvnw.cmd spring-boot:run
