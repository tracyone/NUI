@echo off
setlocal EnableDelayedExpansion
chcp 65001 >nul
rem ============================================================
rem  Amap (com.autonavi.amapauto) navigation + GPS drive test
rem
rem  Start:  Zhuhai Putuo Temple bus stop  (also current position)
rem  Dest :  Zhuhai BIT bus stop
rem  Route:  Jinfeng Rd, through FengHuangShan tunnel, ~6156 m
rem
rem  Usage:
rem    amap_navi_test.bat                 100 km/h
rem    amap_navi_test.bat 80              custom speed
rem    amap_navi_test.bat 100 <serial>    force a device
rem    amap_navi_test.bat 100 <serial> 07 10007 protocol (5s countdown)
rem    amap_navi_test.bat stop            stop driving (device side loop)
rem  Stop: Ctrl-C, then run  amap_navi_test.bat stop
rem
rem  Drive loop runs ON THE DEVICE (one 1s anchor per MOVE, gpsmock fills in
rem  every 0.5s along heading). Do NOT push points from Windows one by one:
rem  each adb call costs 200~600ms RTT plus ping -n 2 (1s), which made the car
rem  crawl at ~0.6Hz and look stalled.
rem
rem  Injection follows gps_sim.bat: am startservice + --es lat/lon
rem  (no --ed, no start-foreground-service => works on old am)
rem ============================================================

if /i "%~1"=="install" (
  call "%~dp0gps_sim.bat" install
  goto end_noenv
)
set "DOSTOP="
if /i "%~1"=="stop" ( set "DOSTOP=1" & set "SPEED_ARG=" ) else ( set "SPEED_ARG=%~1" )

set "SPEED=%SPEED_ARG%"
if "%SPEED%"=="" set "SPEED=100"

rem arg2 = device serial OR navi mode  (07 = 10007 + 5s countdown, 38 = 10038 direct)
rem arg3 = navi mode when arg2 is a serial
set "NAVIMODE=%~3"
set "SERIAL=%~2"
if /i "%SERIAL%"=="07" ( set "NAVIMODE=07" & set "SERIAL=" )
if /i "%SERIAL%"=="38" ( set "NAVIMODE=38" & set "SERIAL=" )
if "%NAVIMODE%"=="" set "NAVIMODE=38"

set "ADB_EXE_LOCAL=%ADB%"
if "%SERIAL%"=="" (
  for /f "skip=1 tokens=1,2" %%a in ('adb devices 2^>nul') do if not defined SERIAL if "%%b"=="device" set "SERIAL=%%a"
)
if not defined SERIAL goto adberr
set "ADB=adb -s %SERIAL%"
if defined ADB_EXE_LOCAL set "ADB=%ADB_EXE_LOCAL% -s %SERIAL%"

for /f %%i in ('%ADB% shell getprop ro.build.version.sdk') do set "SDK=%%i"
if not defined SDK set "SDK=0"

set "PKG=com.nui.gpsmock"
set "SVC=com.nui.gpsmock/.MockGpsService"
set "AMAP=com.autonavi.amapauto"
set "ACT=com.autonavi.amapauto.MainMapActivity"
set "START_NAME=Putuo Temple bus stop"
set "DEST_NAME=BIT-Bus-Stop"
set "DEST_LAT=22.362143"
set "DEST_LON=113.549863"

if defined DOSTOP (
  echo == stop requested ==
  %ADB% shell "touch /data/local/tmp/navi_stop" >nul 2>&1
  %ADB% shell am startservice -n %SVC% -a %PKG%.STOP >nul 2>&1
  echo    navi_stop flag set + STOP sent; the device loop exits within 1s.
  goto end
)

echo == Amap navigation drive test ==
echo    %START_NAME% -^> %DEST_NAME%   %SPEED% km/h
echo    device: %SERIAL%   sdk: %SDK%

rem ---------------- route table ----------------
set /a N=0
for /f "tokens=1-5" %%A in ('findstr /b /c:"D " "%~f0"') do (
  set /a N+=1
  set "LAT[!N!]=%%B"
  set "LON[!N!]=%%C"
  set "HDG[!N!]=%%D"
  set "CUM[!N!]=%%E"
)
if %N% lss 2 goto nodata
set /a TOTAL=CUM[%N%]
set /a TOTM=TOTAL/100
echo    route: %N% points, %TOTM% m

rem ---------------- 1. mock location auth ----------------
echo == 1. mock location auth ==
if %SDK% GEQ 23 (
  %ADB% shell appops set %PKG% android:mock_location allow >nul 2>&1
  %ADB% shell settings put secure mock_location %PKG% >nul 2>&1
) else (
  %ADB% shell settings put secure mock_location 1 >nul 2>&1
)
set "MOCK="
for /f "usebackq delims=" %%o in (`%ADB% shell settings get secure mock_location 2^>nul`) do set "MOCK=%%o"
echo    mock_location = !MOCK!
set "VC=0"
for /f "delims=" %%L in ('%ADB% shell dumpsys package %PKG% ^| findstr /i "versionCode"') do (
  if "!VC!"=="0" for /f "tokens=2 delims==" %%v in ("%%L") do for /f "tokens=1" %%w in ("%%v") do set "VC=%%w"
)
if "!VC!"=="" set "VC=0"
echo    gpsmock versionCode = !VC!    required: 3 or newer

rem ---------------- 2. restart amap ----------------
echo == 2. restart amap ==
%ADB% shell am force-stop %AMAP% >nul 2>&1
%ADB% shell am start -n %AMAP%/%ACT% >nul 2>&1
ping -n 6 127.0.0.1 >nul

rem ---------------- 3. current position = start point ----------------
echo == 3. current position -^> %START_NAME%
call :mock SET !LAT[1]! !LON[1]! !HDG[1]! 0
ping -n 4 127.0.0.1 >nul
set "SEEN="
%ADB% shell dumpsys location > "%TEMP%\amap_loc.txt" 2>nul
findstr /c:"22.315" "%TEMP%\amap_loc.txt" >nul 2>&1
if not errorlevel 1 set "SEEN=1"
if defined SEEN (echo    ok: system location updated) else (echo    [WARN] no 22.315 in dumpsys location - run diag.bat)

rem ---------------- 4. plan route to destination ----------------
rem Amap needs double extras for 10007/10038. Old am (SDK 25 BlueStacks) has no
rem --ed, so the broadcast can only be sent from inside the gpsmock app (action
rem .NAVI). gpsmock v3 or newer is therefore mandatory on such devices.
echo == 4. plan route ==
if %VC% GEQ 3 goto navi_send
echo    [ERROR] gpsmock versionCode=%VC% has no NAVI action.
echo    Run this first:  gps_sim.bat install      (installs v1.2 / versionCode 3)
echo    or:             amap_navi_test.bat install
goto end

:navi_send
set "BC=%TEMP%\amap_bc.txt"
if "%NAVIMODE%"=="07" goto send07
echo    mode 38: KEY_TYPE=10038 (direct navigation, no countdown)
%ADB% shell am startservice -n %SVC% -a %PKG%.NAVI38 --es dlat %DEST_LAT% --es dlon %DEST_LON% --es dname %DEST_NAME% > "%BC%" 2>&1
goto senddone

:send07
echo    mode 07: KEY_TYPE=10007 (route plan + 5s countdown)
%ADB% shell am startservice -n %SVC% -a %PKG%.NAVI --es dlat %DEST_LAT% --es dlon %DEST_LON% --es dname %DEST_NAME% > "%BC%" 2>&1

:senddone
type "%BC%"
ping -n 2 127.0.0.1 >nul
%ADB% shell logcat -d -s NUI.GpsMock > "%TEMP%\amap_log.txt" 2>&1
findstr /c:"NAVI sent" "%TEMP%\amap_log.txt" >nul 2>&1
if errorlevel 1 (
  echo    [WARN] no "NAVI sent" in logcat - check logcat -s NUI.GpsMock
) else (
  echo    ok: navigation intent delivered to Amap
)
ping -n 8 127.0.0.1 >nul
goto plan_done

:plan_done

rem ---------------- 5. drive (device side) ----------------
rem WHY: the old loop pushed one point per iteration from Windows:
rem   adb shell am startservice  (200~600ms RTT on BlueStacks)
rem   + ping -n 2               (~1s)
rem => one point every 1.2~1.8s while the step assumed exactly 1s of travel:
rem    the car moved at ~60% of the requested speed, Amap saw a 0.6Hz stutter,
rem    treated it as GPS drift and kept snapping back = looks stalled.
rem FIX: nothing but the raw route table crosses the wire. Anchors (1 per
rem    second) are interpolated ON THE DEVICE by toybox awk, and the drive
rem    loop also runs there. Each anchor is one MOVE; gpsmock's own loop fills
rem    in every 0.5s along heading, so Amap gets a ~2Hz track and the trip
rem    time matches the requested speed (measured 2.7% over).
echo == 5. build anchors + drive (%SPEED% km/h) ==

rem 5a. route table -> device (raw "D lat lon hdg cum" lines, no math here)
findstr /b /c:"D " "%~f0" > "%TEMP%\navi_route.txt"
%ADB% push "%TEMP%\navi_route.txt" /data/local/tmp/navi_route.txt >nul 2>&1
if errorlevel 1 (
  echo    [ERROR] push route failed - check adb
  goto end
)
rem Windows writes CRLF; the device sh 'read' would keep the \r -> strip
%ADB% shell "tr -d '\r' </data/local/tmp/navi_route.txt >/data/local/tmp/r.lf && mv /data/local/tmp/r.lf /data/local/tmp/navi_route.txt" >nul 2>&1

rem 5b. 1s anchors on device: interp lat/lon along the polyline, heading of next pt
rem     NOTE: no double quotes inside the awk program. cmd would close the outer
rem     quote at the first one. OFMT does the float formatting instead of printf.
%ADB% shell "awk -v sp=%SPEED% -v OFMT=%%.6f '{ n++; LA[n]=$2; LO[n]=$3; HD[n]=$4; CU[n]=$5 } END { total=CU[n]; step=sp*100000/3600; i=1; s=0; while (s<=total) { while (i+1<n && CU[i+1]<=s) i++; a=i; b=i+1; seg=CU[b]-CU[a]; r=(seg>0)?(s-CU[a])/seg:0; print (LA[a]+(LA[b]-LA[a])*r)/1000000, (LO[a]+(LO[b]-LO[a])*r)/1000000, HD[b]/10; s+=step } }' /data/local/tmp/navi_route.txt > /data/local/tmp/navi_anchors.txt"
set "CNT=0"
for /f "tokens=1" %%c in ('%ADB% shell wc -l /data/local/tmp/navi_anchors.txt 2^>nul') do set "CNT=%%c"
if %CNT% lss 10 (
  echo    [ERROR] anchor generation failed (CNT=%CNT%), check:
  echo      adb shell head -3 /data/local/tmp/navi_anchors.txt
  echo      device needs toybox awk + wc (Android 6+); check: adb shell which awk
  goto end
)
echo    anchors: %CNT%   (1 per second, ~%TOTM% m total)
echo    first anchor:
%ADB% shell head -1 /data/local/tmp/navi_anchors.txt

echo == 5. driving along Jinfeng Rd (%SPEED% km/h, 1Hz anchors on device) ==
echo    Ctrl-C to stop the console, then run:  amap_navi_test.bat stop
%ADB% shell "rm -f /data/local/tmp/navi_stop; i=0; while read la lo hd; do if [ -f /data/local/tmp/navi_stop ]; then echo '  [stop] requested'; break; fi; am startservice -n %SVC% -a %PKG%.MOVE --es lat $la --es lon $lo --ef latf $la --ef lonf $lo --ef heading $hd --ef speed %SPEED% >/dev/null 2>&1; i=$((i+1)); if [ $((i %% 10)) -eq 0 ]; then echo '  anchor $i / %CNT%'; fi; sleep 1; done < /data/local/tmp/navi_anchors.txt; am startservice -n %SVC% -a %PKG%.STOP >/dev/null 2>&1; rm -f /data/local/tmp/navi_stop; echo '  [done] $i anchors, STOP sent'"
goto end

rem ==================== helpers ====================

rem :mock ACTION lat_e6 lon_e6 hdg_x10 speed  (output shown)
:mock
setlocal EnableDelayedExpansion
call :fmt6 %~2 _LA
call :fmt6 %~3 _LO
call :fmt1 %~4 _HD
%ADB% shell am startservice -n %SVC% -a %PKG%.%~1 --es lat !_LA! --es lon !_LO! --ef latf !_LA! --ef lonf !_LO! --ef heading !_HD! --ef speed %~5
if errorlevel 1 (
  echo    [WARN] startservice failed, retry with start-foreground-service
  %ADB% shell am start-foreground-service -n %SVC% -a %PKG%.%~1 --es lat !_LA! --es lon !_LO! --ef latf !_LA! --ef lonf !_LO! --ef heading !_HD! --ef speed %~5
)
endlocal
exit /b 0

rem :mockq same but silent
:mockq
setlocal EnableDelayedExpansion
call :fmt6 %~2 _LA
call :fmt6 %~3 _LO
call :fmt1 %~4 _HD
%ADB% shell am startservice -n %SVC% -a %PKG%.%~1 --es lat !_LA! --es lon !_LO! --ef latf !_LA! --ef lonf !_LO! --ef heading !_HD! --ef speed %~5 >nul 2>&1
endlocal
exit /b 0

rem :fmt6 int e6 -> 6 decimals into var %2
:fmt6
setlocal EnableDelayedExpansion
set /a _ip=%~1/1000000
set /a _fp=%~1-_ip*1000000
if !_fp! lss 100000 set "_fp=0!_fp!"
if !_fp! lss 10000 set "_fp=0!_fp!"
if !_fp! lss 1000 set "_fp=0!_fp!"
if !_fp! lss 100 set "_fp=0!_fp!"
if !_fp! lss 10 set "_fp=0!_fp!"
endlocal & set "%~2=%_ip%.%_fp%"
exit /b 0

rem :fmt1 deg x10 -> 1 decimal into var %2
:fmt1
setlocal EnableDelayedExpansion
set /a _ip=%~1/10
set /a _fp=%~1-_ip*10
endlocal & set "%~2=%_ip%.%_fp%"
exit /b 0

:nodata
echo [ERROR] route data missing (the "D " lines at the end of this file)
goto end

:adberr
echo [ERROR] adb: no device. Check: adb devices
goto end

:end_noenv
exit /b 0

:end
endlocal
exit /b 0

D 22315016 113523464 3090 0
D 22315088 113523369 3090 1255
D 22315172 113523443 394 2457
D 22315308 113523574 419 4477
D 22315444 113523706 421 6504
D 22315580 113523837 419 8525
D 22315742 113524001 433 10987
D 22315903 113524166 437 13448
D 22316048 113524301 409 15570
D 22316192 113524437 413 17690
D 22316337 113524572 409 19812
D 22316482 113524707 409 21935
D 22316624 113524834 398 23978
D 22316766 113524962 400 26028
D 22316907 113525089 400 28063
D 22317049 113525216 398 30107
D 22317215 113525360 389 32466
D 22317381 113525503 387 34820
D 22317548 113525646 386 37182
D 22317714 113525790 389 39541
D 22317863 113525908 364 41588
D 22318013 113526025 360 43639
D 22318162 113526143 364 45686
D 22318314 113526255 345 47724
D 22318464 113526366 346 49738
D 22318614 113526476 343 51747
D 22318764 113526587 346 53761
D 22318913 113526697 345 55761
D 22319063 113526808 346 57775
D 22319213 113526918 343 59784
D 22319363 113527029 346 61798
D 22319513 113527140 346 63812
D 22319663 113527250 343 65821
D 22319813 113527361 346 67835
D 22319962 113527471 345 69835
D 22320112 113527582 346 71849
D 22320262 113527692 343 73858
D 22320412 113527803 346 75872
D 22320565 113527928 373 77998
D 22320718 113528054 375 80130
D 22320870 113528179 374 82247
D 22321023 113528305 375 84379
D 22321176 113528430 373 86505
D 22321317 113528553 391 88513
D 22321459 113528676 389 90531
D 22321600 113528799 391 92540
D 22321742 113528922 389 94557
D 22321883 113529045 391 96566
D 22322025 113529168 389 98583
D 22322166 113529292 393 100598
D 22322307 113529415 391 102607
D 22322449 113529538 389 104624
D 22322590 113529661 391 106633
D 22322732 113529784 389 108651
D 22322873 113529907 391 110659
D 22323030 113530037 376 112852
D 22323188 113530168 377 115059
D 22323345 113530298 376 117251
D 22323502 113530428 376 119443
D 22323659 113530558 376 121635
D 22323816 113530688 376 123828
D 22323974 113530819 377 126035
D 22324131 113530949 376 128227
D 22324278 113531070 375 130275
D 22324426 113531191 373 132332
D 22324607 113531340 375 134854
D 22324789 113531490 375 137391
D 22324955 113531621 363 139669
D 22325121 113531752 363 141947
D 22325288 113531880 355 144216
D 22325455 113532009 357 146490
D 22325668 113532164 341 149335
D 22325881 113532320 343 152186
D 22326021 113532420 336 154046
D 22326248 113532576 326 157026
D 22326475 113532731 325 160000
D 22326680 113532872 326 162692
D 22326886 113533013 325 165393
D 22327044 113533114 308 167426
D 22327203 113533214 304 169464
D 22327361 113533315 308 171497
D 22327520 113533416 306 173540
D 22327678 113533516 305 175568
D 22327836 113533617 308 177601
D 22327995 113533718 306 179644
D 22328153 113533819 308 181677
D 22328312 113533919 304 183714
D 22328470 113534020 308 185748
D 22328628 113534121 308 187781
D 22328787 113534221 304 189818
D 22328945 113534322 308 191852
D 22329104 113534423 306 193894
D 22329262 113534524 308 195927
D 22329420 113534624 305 197955
D 22329579 113534725 306 199998
D 22329737 113534826 308 202031
D 22329896 113534926 304 204069
D 22330054 113535027 308 206102
D 22330239 113535095 189 208264
D 22330423 113535162 187 210412
D 22330608 113535230 189 212575
D 22330792 113535297 187 214723
D 22330977 113535365 189 216885
D 22331161 113535432 187 219033
D 22331346 113535500 189 221196
D 22331530 113535567 187 223344
D 22331715 113535635 189 225506
D 22331898 113535687 148 227599
D 22332081 113535740 151 229695
D 22332264 113535792 148 231788
D 22332447 113535845 151 233884
D 22332630 113535897 148 235977
D 22332813 113535950 151 238073
D 22332996 113536002 148 240166
D 22333179 113536055 151 242262
D 22333362 113536107 148 244355
D 22333545 113536160 151 246451
D 22333728 113536212 148 248544
D 22333911 113536265 151 250640
D 22334094 113536317 148 252733
D 22334284 113536340 64 254847
D 22334474 113536364 67 256963
D 22334664 113536388 67 259078
D 22334854 113536411 64 261192
D 22335044 113536434 64 263306
D 22335234 113536458 67 265422
D 22335425 113536482 67 267548
D 22335615 113536505 64 269662
D 22335805 113536529 67 271778
D 22335995 113536552 64 273892
D 22336185 113536575 64 276006
D 22336375 113536599 67 278122
D 22336565 113536623 67 280237
D 22336755 113536646 64 282351
D 22336942 113536639 3580 284420
D 22337130 113536633 3583 286500
D 22337317 113536626 3580 288569
D 22337505 113536620 3583 290649
D 22337692 113536613 3580 292718
D 22337880 113536607 3583 294797
D 22338067 113536600 3580 296866
D 22338255 113536594 3583 298946
D 22338442 113536587 3580 301015
D 22338630 113536581 3583 303095
D 22338817 113536574 3580 305164
D 22339005 113536568 3583 307243
D 22339192 113536561 3580 309312
D 22339379 113536554 3580 311381
D 22339567 113536548 3583 313461
D 22339754 113536541 3580 315530
D 22339942 113536535 3583 317610
D 22340129 113536528 3580 319679
D 22340317 113536522 3583 321758
D 22340504 113536515 3580 323827
D 22340692 113536509 3583 325907
D 22340879 113536502 3580 327976
D 22341067 113536496 3583 330056
D 22341254 113536489 3580 332125
D 22341439 113536466 3534 334184
D 22341624 113536443 3534 336243
D 22341810 113536420 3534 338314
D 22341995 113536397 3534 340373
D 22342180 113536374 3534 342432
D 22342361 113536358 3553 344440
D 22342543 113536341 3550 346460
D 22342724 113536325 3553 348469
D 22342905 113536309 3553 350477
D 22343176 113536288 3559 353481
D 22343446 113536267 3559 356474
D 22343652 113536266 3597 358752
D 22343858 113536265 3597 361030
D 22344093 113536274 20 363630
D 22344329 113536283 20 366241
D 22344514 113536304 60 368298
D 22344699 113536324 57 370354
D 22344981 113536353 55 373487
D 22345161 113536389 105 375511
D 22345342 113536425 105 377547
D 22345523 113536461 105 379582
D 22345703 113536497 105 381607
D 22345897 113536547 135 383813
D 22346091 113536596 132 386017
D 22346285 113536646 135 388223
D 22346505 113536709 149 390740
D 22346724 113536771 148 393244
D 22346944 113536834 149 395762
D 22347171 113536922 198 398431
D 22347348 113536969 139 400447
D 22347526 113537017 141 402476
D 22347703 113537064 139 404492
D 22347880 113537111 139 406508
D 22348058 113537158 138 408535
D 22348235 113537205 139 410551
D 22348412 113537253 142 412570
D 22348590 113537300 138 414597
D 22348767 113537347 139 416613
D 22348944 113537394 139 418629
D 22349122 113537442 141 420658
D 22349299 113537489 139 422674
D 22349444 113537527 137 424325
D 22349667 113537573 109 426835
D 22349890 113537619 109 429346
D 22350113 113537665 109 431857
D 22350364 113537725 125 434701
D 22350616 113537785 125 437555
D 22350800 113537834 139 439651
D 22350985 113537883 139 441758
D 22351187 113537942 152 444072
D 22351389 113538002 155 446390
D 22351591 113538061 152 448705
D 22351764 113538119 173 450709
D 22351938 113538176 170 452720
D 22352111 113538234 173 454724
D 22352285 113538292 172 456739
D 22352459 113538349 170 458750
D 22352632 113538407 173 460754
D 22352819 113538475 187 462937
D 22353006 113538543 187 465120
D 22353193 113538611 187 467303
D 22353403 113538696 207 469785
D 22353613 113538780 204 472262
D 22353820 113538868 216 474724
D 22354028 113538956 215 477196
D 22354202 113539033 224 479277
D 22354377 113539109 220 481364
D 22354551 113539186 224 483445
D 22354728 113539269 236 485581
D 22354905 113539351 233 487712
D 22355082 113539434 236 489848
D 22355275 113539532 253 492208
D 22355467 113539631 256 494563
D 22355660 113539729 253 496924
D 22355826 113539820 270 498985
D 22355991 113539912 274 501040
D 22356223 113540076 334 504112
D 22356415 113540178 263 506480
D 22356608 113540279 260 508854
D 22356800 113540381 263 511223
D 22356969 113540477 279 513336
D 22357139 113540572 275 515455
D 22357308 113540668 279 517569
D 22357471 113540757 269 519591
D 22357633 113540847 274 521608
D 22357796 113540936 269 523630
D 22357959 113541026 272 525657
D 22358121 113541115 271 527669
D 22358284 113541205 272 529695
D 22358447 113541294 269 531717
D 22358609 113541384 274 533734
D 22358772 113541473 269 535756
D 22358935 113541563 272 537782
D 22359098 113541652 269 539804
D 22359260 113541741 271 541816
D 22359423 113541831 272 543843
D 22359586 113541920 269 545865
D 22359748 113542010 274 547881
D 22359911 113542099 269 549903
D 22360074 113542189 272 551930
D 22360236 113542278 271 553942
D 22360399 113542368 272 555968
D 22360562 113542457 269 557990
D 22360724 113542547 274 560007
D 22360887 113542636 269 562029
D 22361162 113542787 271 565444
D 22361332 113542880 270 567554
D 22361501 113542973 271 569653
D 22361671 113543067 272 571767
D 22361840 113543160 271 573867
D 22362010 113543253 270 575977
D 22362179 113543346 271 578076
D 22362349 113543440 272 580191
D 22362518 113543533 271 582290
D 22362688 113543626 270 584400
D 22362998 113543796 270 588249
D 22363173 113543893 273 590426
D 22363349 113543989 269 592609
D 22363524 113544086 273 594786
D 22363700 113544182 269 596969
D 22363875 113544279 273 599146
D 22364051 113544375 269 601329
D 22364226 113544472 273 603507
D 22364389 113544562 272 605533
D 22364552 113544651 269 607555
D 22364714 113544741 273 609572
D 22364877 113544830 269 611594
D 22365040 113544920 272 613620
D 22365128 113544751 2992 615614