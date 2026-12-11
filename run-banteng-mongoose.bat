@echo off
call "%~dp0run-banteng-toastcore.bat" "%~dp0..\barn\mongoose.db.new" true
exit /b %ERRORLEVEL%
