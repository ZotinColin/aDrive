@echo off
node --max-old-space-size=96 --max-semi-space-size=2 "%~dp0mcp\dist\index.js" %*
