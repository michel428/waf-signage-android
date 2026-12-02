# WAF Signage — liste les appareils du réseau du club et ce qu'ils acceptent
# (SSH 22, ADB 5555, VNC 5900) pour retrouver l'IP du PC Linux ou d'une box.
$ErrorActionPreference = 'SilentlyContinue'
$me = Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notmatch '^(127|169\.254)\.' -and $_.PrefixOrigin -ne 'WellKnown' } | Sort-Object InterfaceMetric | Select-Object -First 1
if (-not $me) { Write-Host 'Pas de réseau détecté sur ce PC.'; Read-Host 'Entrée pour fermer'; exit }
$base = ($me.IPAddress -split '\.')[0..2] -join '.'
Write-Host "Ce PC : $($me.IPAddress) — analyse de $base.1 à $base.254 (environ 10 s)..." -ForegroundColor Magenta
$ports = @{22 = 'SSH'; 5555 = 'ADB (box Android)'; 5900 = 'VNC (écran à distance)'}
$res = @{}
foreach ($port in $ports.Keys) {
  $tasks = @{}
  1..254 | ForEach-Object { $ip = "$base.$_"; $c = New-Object Net.Sockets.TcpClient; $tasks[$ip] = @($c, $c.ConnectAsync($ip, $port)) }
  Start-Sleep -Milliseconds 1500
  foreach ($ip in $tasks.Keys) { $c, $t = $tasks[$ip]; if ($t.Status -eq 'RanToCompletion' -and $c.Connected) { if (-not $res[$ip]) { $res[$ip] = @() }; $res[$ip] += $ports[$port] }; $c.Close() }
}
# Appareils présents (même sans port ouvert) : table ARP + nom réseau
1..254 | ForEach-Object { $p = New-Object Net.NetworkInformation.Ping; [void]$p.SendPingAsync("$base.$_", 400) }
Start-Sleep -Milliseconds 1500
$arp = arp -a | Select-String "$([regex]::Escape($base))\.\d+" | ForEach-Object { ($_ -split '\s+')[1,2] }
$all = @{}
for ($k = 0; $k -lt $arp.Count; $k += 2) { $all[$arp[$k]] = $arp[$k + 1] }
foreach ($ip in $res.Keys) { if (-not $all.ContainsKey($ip)) { $all[$ip] = '' } }
Write-Host ''
'{0,-16} {1,-19} {2,-28} {3}' -f 'IP', 'Adresse MAC', 'Nom', 'Accès' | Write-Host -ForegroundColor Cyan
foreach ($ip in ($all.Keys | Sort-Object { [int]($_ -split '\.')[3] })) {
  $name = ''; try { $name = [Net.Dns]::GetHostEntry($ip).HostName } catch {}
  $acc = if ($res[$ip]) { $res[$ip] -join ', ' } else { '' }
  $line = '{0,-16} {1,-19} {2,-28} {3}' -f $ip, $all[$ip], $name, $acc
  if ($acc -match 'SSH|VNC') { Write-Host $line -ForegroundColor Green } else { Write-Host $line }
}
Write-Host ''
Write-Host 'Le PC Linux est en général la ligne verte avec SSH ou VNC (son nom contient souvent « debian » ou « waf »).'
Read-Host 'Entrée pour fermer'
