@echo off
if not exist out mkdir out
javac -cp "lib\*" -d out *.java
if %errorlevel% neq 0 exit /b %errorlevel%
java -cp "out;lib\*" Main %*
