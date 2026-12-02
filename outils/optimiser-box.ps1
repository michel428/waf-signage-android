# WAF Signage — optimisation de la box Android (Rockchip X88 Pro 13, Android 13)
# Désactive les applis inutiles qui tournent en fond, coupe les animations et la mise en veille,
# protège l'appli WAF. Tout est RÉVERSIBLE : voir le fichier « annuler-optimisation.txt » créé à côté.
$ErrorActionPreference = 'SilentlyContinue'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$pkg  = 'fr.wafforme.signage'
function Titre($t) { Write-Host ''; Write-Host "== $t ==" -ForegroundColor Magenta }

# ADB (même logique que MAJ-BOX)
$adb = (Get-Command adb.exe).Source
if (-not $adb) { foreach ($p in "$here\platform-tools\adb.exe", "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe", 'C:\platform-tools\adb.exe') { if (Test-Path $p) { $adb = $p; break } } }
if (-not $adb) {
  Write-Host 'Téléchargement des outils ADB (Google)...'
  $zip = "$env:TEMP\platform-tools.zip"
  Invoke-WebRequest 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile $zip -UseBasicParsing
  Expand-Archive $zip -DestinationPath $here -Force
  $adb = "$here\platform-tools\adb.exe"
}

# IP de la box
Titre 'Box'
$ip = Read-Host 'IP de la box (voir menu de l''appli ou TROUVER-ECRANS.bat)'
if (-not $ip) { exit }
$s = "${ip}:5555"
& $adb connect $s | Write-Host
$model = (& $adb -s $s shell getprop ro.product.model | Out-String).Trim()
if (-not $model) { Write-Host 'Box injoignable ou non autorisée (accepte « Autoriser le débogage » sur l''écran).' -ForegroundColor Red; Read-Host 'Entrée pour fermer'; exit }
Write-Host "Connecté : $model"
function Sh($c) { & $adb -s $s shell $c 2>&1 | Out-String }

# 1) Applis inutiles qui tournent en fond (mémoire / processeur)
Titre 'Applis inutiles désactivées'
$off = @(
  'com.cghs.stresstest',                 # test de charge du fabricant (tourne en permanence !)
  'com.rockchip.devicetest', 'com.francis.wifitest', 'com.charon.rocketfly',
  'com.android.vending',                 # Play Store (≈ 400 Mo en fond) — réactivable pour mettre à jour WebView
  'com.google.android.apps.turbo', 'com.google.android.apps.wellbeing',
  'com.google.android.googlequicksearchbox', 'com.google.android.feedback',
  'com.google.android.partnersetup', 'com.google.android.as', 'com.google.android.as.oss',
  'com.google.android.tag', 'com.google.android.gms.location.history', 'com.google.android.gms.supervision',
  'com.google.android.adservices.api', 'com.google.android.ondevicepersonalization.services',
  'com.google.android.printservice.recommendation', 'com.android.printspooler',
  'com.google.android.syncadapters.calendar', 'com.android.providers.calendar',
  'zeasn.open.technical.tv.store', 'com.rockchips.mediacenter', 'com.droidlogic.FileBrower',
  'com.android.music', 'com.android.gallery3d', 'com.android.camera2', 'com.android.calculator2',
  'com.android.dreams.basic', 'com.android.inputmethod.pinyin', 'android.rockchip.update.service',
  'com.tiktok.tv', 'com.mm.droid.livetv.tvees', 'com.ionitech.airscreen'   # applis ajoutées, inutiles ici
)
$undo = @()
foreach ($p in $off) {
  $r = Sh "pm disable-user --user 0 $p"
  if ($r -match 'new state: disabled') { Write-Host "  ✓ $p"; $undo += "adb -s $s shell pm enable $p" }
  else { Write-Host "  – $p (déjà absent / non modifiable)" -ForegroundColor DarkGray }
}

# 2) Affichage fluide et jamais en veille
Titre 'Affichage'
Sh 'settings put global window_animation_scale 0' | Out-Null
Sh 'settings put global transition_animation_scale 0' | Out-Null
Sh 'settings put global animator_duration_scale 0' | Out-Null
Sh 'settings put secure screensaver_enabled 0' | Out-Null
Sh 'settings put secure screensaver_activate_on_sleep 0' | Out-Null
Sh 'settings put system screen_off_timeout 2147483647' | Out-Null
Sh 'settings put global stay_on_while_plugged_in 7' | Out-Null
Write-Host '  ✓ animations système coupées, économiseur d''écran et mise en veille désactivés'

# 3) Protéger l'appli WAF
Titre 'Appli WAF Signage'
Sh "dumpsys deviceidle whitelist +$pkg" | Out-Null                     # jamais endormie par l'économie d'énergie
Sh "cmd appops set $pkg RUN_IN_BACKGROUND allow" | Out-Null
Sh "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow" | Out-Null          # relance fiable au démarrage
Sh "cmd appops set $pkg REQUEST_INSTALL_PACKAGES allow" | Out-Null     # mises à jour automatiques
Write-Host '  ✓ exemptée de l''économie d''énergie, relance au démarrage et mises à jour autorisées'
Write-Host '  Compilation optimisée de l''appli et de WebView (1 à 3 min)...'
Sh "cmd package compile -m speed -f $pkg" | Out-Null
Sh 'cmd package compile -m speed -f com.google.android.webview' | Out-Null
Write-Host '  ✓ fait'

# 4) Adaptateur USB-DMX : WAF Signage devient l'appli « par défaut » → plus de demande au démarrage
Titre 'Adaptateur USB-DMX (lumières)'
$rootOk = $false
$r = (& $adb -s $s root 2>&1 | Out-String)
if ($r -notmatch 'cannot run as root') {
  Start-Sleep -Seconds 4
  & $adb connect $s | Out-Null
  Start-Sleep -Seconds 1
  $rootOk = ((Sh 'id -u').Trim() -eq '0')
}
if ($rootOk) {
  $xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>`r`n<settings>`r`n    <preference package=`"$pkg`">`r`n        <usb-device vendor-id=`"1027`" product-id=`"24577`" />`r`n        <usb-device vendor-id=`"1027`" />`r`n    </preference>`r`n</settings>`r`n"
  $tmp = "$env:TEMP\usb_device_manager.xml"
  [IO.File]::WriteAllText($tmp, ($xml -replace "`r", ''), (New-Object Text.UTF8Encoding $false))
  & $adb -s $s push $tmp /data/local/tmp/usb_device_manager.xml | Out-Null
  $f = '/data/system/users/0/usb_device_manager.xml'
  Sh "cp /data/local/tmp/usb_device_manager.xml $f && chown system:system $f && chmod 600 $f && restorecon $f; rm -f /data/local/tmp/usb_device_manager.xml" | Out-Null
  if ((Sh "cat $f") -match $pkg) { Write-Host '  ✓ WAF Signage est l''appli par défaut de l''adaptateur (actif après redémarrage)'; $needReboot = $true }
  else { Write-Host '  ✗ écriture impossible' -ForegroundColor Yellow }
  & $adb -s $s unroot | Out-Null; Start-Sleep -Seconds 3; & $adb connect $s | Out-Null
} else {
  Write-Host '  ✗ accès root ADB refusé sur cette box : rebranche l''adaptateur et coche « Toujours » si la fenêtre apparaît.' -ForegroundColor Yellow
}

# 5) Validation automatique de la fenêtre d'autorisation USB (si elle revient malgré tout)
$svc = "$pkg/$pkg.UsbAutoAccept"
$cur = (Sh 'settings get secure enabled_accessibility_services').Trim()
if ($cur -notmatch [regex]::Escape($svc)) {
  $new = if ($cur -and $cur -ne 'null') { "$cur`:$svc" } else { $svc }
  Sh "settings put secure enabled_accessibility_services $new" | Out-Null
}
Sh 'settings put secure accessibility_enabled 1' | Out-Null
if ((Sh 'settings get secure enabled_accessibility_services') -match 'UsbAutoAccept') { Write-Host '  ✓ la fenêtre « Autoriser l''accès USB » sera validée automatiquement' }
else { Write-Host '  – validation automatique : nécessite la dernière version de l''appli' -ForegroundColor DarkGray }

# Fichier pour tout annuler
$undo += 'adb -s ' + $s + ' shell settings put global window_animation_scale 1'
$undo += 'adb -s ' + $s + ' shell settings put global transition_animation_scale 1'
$undo += 'adb -s ' + $s + ' shell settings put global animator_duration_scale 1'
$undo | Set-Content "$here\annuler-optimisation.txt" -Encoding UTF8
Write-Host ''
Write-Host "Terminé. Pour annuler : commandes dans annuler-optimisation.txt" -ForegroundColor Green
if ($needReboot) { Write-Host 'Un redémarrage est nécessaire pour l''adaptateur DMX.' -ForegroundColor Yellow }
if ((Read-Host 'Redémarrer la box maintenant ? (o/n)') -eq 'o') { Sh 'sync; sleep 2; svc power reboot' | Out-Null; Write-Host 'Redémarrage...' }
Read-Host 'Entrée pour fermer'
