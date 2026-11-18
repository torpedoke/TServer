@echo off
setlocal

where py.exe >nul 2>&1
if errorlevel 1 goto check_python
py.exe -3 -c "import sys; sys.exit('Python 3.11 or newer is required.') if sys.version_info < (3, 11) else None; import tkinter"
if not errorlevel 1 goto launch_py

:check_python
where python.exe >nul 2>&1
if errorlevel 1 goto missing_python
python.exe -c "import sys; sys.exit('Python 3.11 or newer is required.') if sys.version_info < (3, 11) else None; import tkinter"
if errorlevel 1 goto missing_python
python.exe "%~dp0expansion_gui.py"
goto launched

:launch_py
py.exe -3 "%~dp0expansion_gui.py"

:launched
set "expansion_status=%ERRORLEVEL%"
if "%expansion_status%"=="0" exit /b 0
echo The expansion pack tool exited with code %expansion_status%.
pause
exit /b %expansion_status%

:missing_python
echo Install Python 3.11 or newer with Tcl/Tk and make py.exe or python.exe available on PATH.
pause
exit /b 1
