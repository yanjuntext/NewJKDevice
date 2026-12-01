@echo off
setlocal
set SRC=d:\wyj-git\NewJKDevice\localrecording\third_party\mp4v2_h265_android\mp4v2_src\mp4v2-2.0.0
set DST=d:\wyj-git\NewJKDevice\localrecording\third_party\mp4v2

if not exist "%DST%" mkdir "%DST%"

robocopy "%SRC%\include" "%DST%\include" /E /NFL /NDL /NJH /NJS /NP
robocopy "%SRC%\src" "%DST%\src" /E /NFL /NDL /NJH /NJS /NP
robocopy "%SRC%\libplatform" "%DST%\libplatform" /E /NFL /NDL /NJH /NJS /NP
robocopy "%SRC%\libutil" "%DST%\libutil" /E /NFL /NDL /NJH /NJS /NP

echo DONE
endlocal
