# Dedupe mock JVMs: keep newest per --robot.serial-no, kill stale duplicates
$mocks = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -match 'qcrobotmock' }
$bySn = @{}
foreach ($m in $mocks) {
    if ($m.CommandLine -match 'robot\.serial-no=([^\s]+)') {
        $sn = $matches[1]
        if (-not $bySn.ContainsKey($sn)) { $bySn[$sn] = @() }
        $bySn[$sn] += $m
    }
}
$killed = 0
foreach ($sn in $bySn.Keys) {
    $group = $bySn[$sn] | Sort-Object CreationDate -Descending
    for ($i = 1; $i -lt $group.Count; $i++) {
        Stop-Process -Id $group[$i].ProcessId -Force -ErrorAction SilentlyContinue
        $killed++
    }
}
Write-Output "unique SNs: $($bySn.Keys.Count), killed stale duplicates: $killed"
