param(
    [int]$Port = 8765,
    [int]$VersionCode = 13,
    [string]$VersionName = "1.3.1",
    [string]$Notes = "v1.3.1 内置国内 GitHub 镜像加速与自动故障切换（gh-proxy / ghfast / jsDelivr），新增 GitHub 远程源与电脑局域网源一键切换及实时下载速度显示"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$ApkPath = Join-Path $Root "android-app\app\build\outputs\apk\debug\app-debug.apk"

if (-not (Test-Path $ApkPath)) {
    throw "APK not found at $ApkPath. Please build the APK first."
}

$LanIp = (Get-NetIPAddress -AddressFamily IPv4 | Where-Object {
    $_.IPAddress -notlike "127.*" -and
    $_.IPAddress -notlike "169.254.*" -and
    $_.InterfaceAlias -notlike "*Loopback*" -and
    $_.InterfaceAlias -notlike "*vEthernet*" -and
    $_.InterfaceAlias -notlike "*WSL*" -and
    $_.InterfaceAlias -notlike "*VMware*"
} | Sort-Object { if ($_.IPAddress -like "192.168.*") { 0 } else { 1 } } | Select-Object -First 1 -ExpandProperty IPAddress)
if (-not $LanIp) { $LanIp = "127.0.0.1" }

$BaseUrl = "http://${LanIp}:${Port}"
$MetaJson = @{
    versionCode = $VersionCode
    versionName = $VersionName
    notes       = $Notes
} | ConvertTo-Json -Compress

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host " 留声 (Vinyx) 局域网更新服务器已启动！" -ForegroundColor Green
Write-Host " 请在手机「留声 → 设置 → 更新源地址」中填入：" -ForegroundColor Yellow
Write-Host "   $BaseUrl/version.json" -ForegroundColor White
Write-Host " 按 Ctrl+C 停止服务" -ForegroundColor DarkGray
Write-Host "============================================================" -ForegroundColor Cyan

$MetaB64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($MetaJson))

# Use built-in Node.js http server so no Windows admin URLACL is needed!
$nodeScript = @"
const http = require('http');
const fs = require('fs');
const apkPath = process.argv[1];
const meta = JSON.parse(Buffer.from(process.argv[2], 'base64').toString('utf8'));
const port = Number(process.argv[3]);

const server = http.createServer((req, res) => {
  console.log(new Date().toISOString(), req.method, req.url, 'from', req.socket.remoteAddress);
  if (req.url === '/version.json') {
    const host = req.headers.host || ('127.0.0.1:' + port);
    const body = JSON.stringify({ ...meta, apkUrl: 'http://' + host + '/vinyx-latest.apk' });
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(body);
  } else if (req.url === '/vinyx-latest.apk') {
    const stat = fs.statSync(apkPath);
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Length': stat.size
    });
    fs.createReadStream(apkPath).pipe(res);
  } else {
    res.writeHead(404);
    res.end('Not Found');
  }
});
server.listen(port, '0.0.0.0', () => console.log('Listening on 0.0.0.0:' + port));
"@

node -e $nodeScript $ApkPath $MetaB64 $Port
