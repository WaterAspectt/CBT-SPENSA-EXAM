@echo off
title Lepas Mode Kiosk Penuh (Device Owner) - CBT SPENSA-EXAM
echo ==================================================================
echo  MELEPAS MODE KIOSK MUTLAK (ANDROID DEVICE OWNER VIA ADB)
echo ==================================================================
echo.
adb devices
echo.
adb shell dpm remove-active-admin id.sch.spensa.cbtexam/.KioskDeviceAdminReceiver
echo.
echo Selesai. Jika muncul "Success", aplikasi kini dapat dilepas normal.
pause
