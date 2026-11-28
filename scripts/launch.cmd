@echo off
rem PostgreSQL + the API with docker compose, then follow the app logs (Ctrl+C stops following, not the stack).
cd /d "%~dp0.." || exit /b 1
docker compose up -d --build || exit /b 1
docker compose logs -f app
