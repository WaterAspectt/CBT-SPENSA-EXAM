@echo off
title Aktifkan Mode Kiosk Penuh (Device Owner) - CBT SPENSA-EXAM
echo ==================================================================
echo  AKTIVASI MODE KIOSK MUTLAK (ANDROID DEVICE OWNER VIA ADB)
echo  Khusus HP/Tablet milik sekolah (semua akun Google dihapus dulu)
echo ==================================================================
echo.
adb devices
echo.
echo Menetapkan CBT SPENSA-EXAM sebagai Device Owner...
adb shell dpm set-device-owner id.sch.spensa.cbtexam/.KioskDeviceAdminReceiver
echo.
echo Selesai. Jika muncul "Success", perangkat kini terkunci mutlak saat ujian.
echo Untuk melepas permanen nanti, jalankan:
echo   adb shell dpm remove-active-admin id.sch.spensa.cbtexam/.KioskDeviceAdminReceiver
pause
