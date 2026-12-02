# WAF Signage — trouver la box Android sur le réseau et installer la dernière appli
# Lancer avec « MAJ-BOX.bat » (double-clic). Le PC doit être sur le même réseau que la box.
$ErrorActionPreference = 'SilentlyContinue'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$pkg  = 'fr.wafforme.signage'
$apkUrl = 'https://github.com/michel428/waf-signage-android/releases/latest/download/waf-signage.apk'
function Titre($t) { Write-Host ''; Write-Host "== $t ==" -ForegroundColor Magenta }

# 1) ADB : déjà installé, sinon téléchargé à côté du script (outils officiels Google)
Titre 'Outil ADB'
$adb = (Get-Command adb.exe).Source
if (-not $adb) { foreach ($p in "$here\platform-tools\adb.exe", "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe", 'C:\platform-tools\adb.exe') { if (Test-Path $p) { $adb = $p; break } } }
if (-not $adb) {
  Write-Host 'Téléchargement des outils ADB (Google)...'
  $zip = "$env:TEMP\platform-tools.zip"
  Invoke-WebRequest 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile $zip -UseBasicParsing
  Expand-Archive $zip -DestinationPath $here -Force
  $adb = "$here\platform-tools\adb.exe"
}
if (-not (Test-Path $adb)) { Write-Host 'ADB introuvable. Abandon.' -ForegroundColor Red; Read-Host 'Entrée pour fermer'; exit }
Write-Host "OK : $adb"

# 2) Réseau du PC
Titre 'Réseau'
$me = Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notmatch '^(127|169\.254)\.' -and $_.PrefixOrigin -ne 'WellKnown' } | Sort-Object InterfaceMetric | Select-Object -First 1
if (-not $me) { Write-Host 'Pas de réseau détecté sur ce PC.' -ForegroundColor Red; Read-Host 'Entrée pour fermer'; exit }
$base = ($me.IPAddress -split '\.')[0..2] -join '.'
Write-Host "Ce PC : $($me.IPAddress)  → recherche des box sur $base.1 à $base.254 (port ADB 5555)..."

# 3) Recherche des appareils qui répondent sur le port ADB
$tasks = @{}
1..254 | ForEach-Object { $ip = "$base.$_"; $c = New-Object Net.Sockets.TcpClient; $tasks[$ip] = @($c, $c.ConnectAsync($ip, 5555)) }
Start-Sleep -Milliseconds 1500
$found = @()
foreach ($ip in $tasks.Keys) { $c, $t = $tasks[$ip]; if ($t.Status -eq 'RanToCompletion' -and $c.Connected) { $found += $ip }; $c.Close() }
$found = $found | Sort-Object { [int]($_ -split '\.')[3] }
if (-not $found) {
  Write-Host 'Aucune box trouvée avec ADB réseau activé.' -ForegroundColor Yellow
  Write-Host 'Sur la box : Paramètres → À propos → appuyer 7 fois sur « Numéro de build », puis Options développeurs → Débogage USB + Débogage réseau (ADB over network).'
  Write-Host 'Appareils vus sur le réseau (table ARP) :'; arp -a | Select-String $base
  Read-Host 'Entrée pour fermer'; exit
}

# 4) Identification
Titre 'Box trouvées'
$i = 0; $list = @()
foreach ($ip in $found) {
  & $adb connect "${ip}:5555" | Out-Null
  $s = "${ip}:5555"
  $model = (& $adb -s $s shell getprop ro.product.model 2>$null | Out-String).Trim()
  $andv  = (& $adb -s $s shell getprop ro.build.version.release 2>$null | Out-String).Trim()
  $ver   = (& $adb -s $s shell "dumpsys package $pkg | grep versionName" 2>$null | Out-String).Trim() -replace '.*versionName=', ''
  if (-not $model) { $model = '(non autorisé : accepte « Autoriser le débogage » sur l''écran de la box, puis relance)' }
  $i++; $list += $s
  Write-Host ("[{0}] {1}  ·  {2}  ·  Android {3}  ·  appli WAF {4}" -f $i, $ip, $model, $andv, ($(if ($ver) { $ver } else { 'absente' })))
}
$n = Read-Host "`nNuméro de la box à mettre à jour (ou Entrée pour quitter)"
if (-not $n -or [int]$n -lt 1 -or [int]$n -gt $list.Count) { exit }
$s = $list[[int]$n - 1]

# 5) Téléchargement + installation
Titre 'Mise à jour'
$apk = "$env:TEMP\waf-signage.apk"
Write-Host 'Téléchargement de la dernière appli (GitHub)...'
Invoke-WebRequest $apkUrl -OutFile $apk -UseBasicParsing
if (-not (Test-Path $apk) -or (Get-Item $apk).Length -lt 100000) { Write-Host 'Téléchargement raté.' -ForegroundColor Red; Read-Host 'Entrée pour fermer'; exit }
Write-Host 'Installation sur la box (l''écran va se fermer quelques secondes)...'
$out = (& $adb -s $s install -r $apk 2>&1 | Out-String)
Write-Host $out
if ($out -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match') {
  Write-Host "L'appli installée n'a pas la même signature que la nouvelle : il faut la désinstaller d'abord." -ForegroundColor Yellow
  Write-Host "Attention : l'écran devra être ré-associé (code d'appairage) après."
  if ((Read-Host 'Désinstaller puis réinstaller ? (o/n)') -eq 'o') { & $adb -s $s uninstall $pkg; $out = (& $adb -s $s install $apk 2>&1 | Out-String); Write-Host $out }
}
if ($out -match 'Success') {
  # Autoriser les futures mises à jour automatiques + relancer l'appli
  & $adb -s $s shell appops set $pkg REQUEST_INSTALL_PACKAGES allow | Out-Null
  & $adb -s $s shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
  $ver = (& $adb -s $s shell "dumpsys package $pkg | grep versionName" | Out-String).Trim() -replace '.*versionName=', ''
  Write-Host "Mise à jour réussie : appli WAF $ver. Les prochaines mises à jour pourront se faire toutes seules." -ForegroundColor Green
  Write-Host "IP de cette box : $($s -replace ':5555','')  (pense à la fixer dans la box internet)"
} else { Write-Host 'Échec : copie le message ci-dessus à Claude.' -ForegroundColor Red }
Read-Host "`nEntrée pour fermer"
