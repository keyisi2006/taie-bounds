@echo off
setlocal
docker run --rm -it ^
  --mount "type=bind,source=%~dp0.,target=/workspace/handout" ^
  --mount "type=volume,source=sa-labs-gradle,target=/opt/gradle-cache" ^
  --workdir /workspace/handout ^
  sa-labs-dev:latest bash
exit /b %errorlevel%
