@echo off
setlocal
set APP_HOME=%~dp0
set JAR=%APP_HOME%gradle\wrapper\gradle-wrapper.jar
set URL=https://raw.githubusercontent.com/gradle/gradle/v8.9.0/gradle/wrapper/gradle-wrapper.jar
set SHA=498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17
if not exist "%JAR%" (
  echo Gradle wrapper JAR not bundled; fetching official Gradle 8.9 wrapper...
  powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; Invoke-WebRequest -UseBasicParsing '%URL%' -OutFile '%JAR%.tmp'; $h=(Get-FileHash '%JAR%.tmp' -Algorithm SHA256).Hash.ToLower(); if ($h -ne '%SHA%') { Remove-Item '%JAR%.tmp' -ErrorAction SilentlyContinue; throw 'Gradle wrapper checksum mismatch' }; Move-Item -Force '%JAR%.tmp' '%JAR%'"
  if errorlevel 1 exit /b 1
)
java -Dorg.gradle.appname=gradlew -classpath "%JAR%" org.gradle.wrapper.GradleWrapperMain %*
endlocal
