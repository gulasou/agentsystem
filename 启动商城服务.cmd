@echo off
cd /d "%~dp0"
echo Admin: http://127.0.0.1:8075/admin
".venv\Scripts\python.exe" -X utf8 -B -m uvicorn app:app --host 127.0.0.1 --port 8075
if errorlevel 1 pause
