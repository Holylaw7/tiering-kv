# 环境固化：强制使用 JDK 25（项目唯一支持版本，maven.compiler.release=25）
# 用法（PowerShell）：
#   . .\scripts\env.ps1          # dot-source，影响当前会话
#   powershell -NoProfile -Command ". .\scripts\env.ps1; mvn -B test"
#
# 背景：部分 Windows 主机 Machine PATH 中可能残留旧版 JDK（如 JDK 17/21）或 Oracle javapath，
# 且 Machine PATH 优先于 User PATH。该脚本在会话级将 JDK 25 置顶并剔除旧版条目，无需管理员权限。
# 可通过环境变量 TIERING_JDK25_HOME 显式指定 JDK 25 安装目录。

$ErrorActionPreference = 'Stop'

$candidates = @()
if ($env:TIERING_JDK25_HOME) {
    $candidates += $env:TIERING_JDK25_HOME
}
if ($env:JAVA_HOME) {
    $candidates += $env:JAVA_HOME
}
$candidates += @(
    'C:\Program Files\Eclipse Adoptium\jdk-25*',
    'C:\Program Files\Microsoft\jdk-25*',
    'C:\Program Files\Java\jdk-25*'
)

$Jdk25 = $null
foreach ($pattern in $candidates) {
    foreach ($dir in (Get-Item -Path $pattern -ErrorAction SilentlyContinue)) {
        $javaExe = Join-Path $dir.FullName 'bin\java.exe'
        if (Test-Path $javaExe) {
            $verLine = (& $javaExe -version 2>&1 | Select-Object -First 1) -as [string]
            if ($verLine -match '"25(\.|")') {
                $Jdk25 = $dir.FullName
                break
            }
        }
    }
    if ($Jdk25) { break }
}

if (-not $Jdk25) {
    throw "未找到 JDK 25：请安装 Temurin/Microsoft JDK 25 或设置 `$env:TIERING_JDK25_HOME 指向 JDK 25 根目录。"
}

$env:JAVA_HOME = $Jdk25
$env:MAVEN_OPTS = ($env:MAVEN_OPTS + ' -Dfile.encoding=UTF-8').Trim()

# 剔除旧版 JDK / Oracle javapath 条目，再把 JDK 25 置顶
$kept = ($env:PATH -split ';') |
    Where-Object { $_ -and ($_ -notmatch 'jdk-(17|21)\..*\\bin') -and ($_ -notmatch 'Oracle\\Java\\javapath') }
$env:PATH = (@($Jdk25 + '\bin') + $kept) -join ';'

Write-Host "[env] JAVA_HOME = $env:JAVA_HOME" -ForegroundColor Green
& (Join-Path $Jdk25 'bin\java.exe') -version 2>&1 | ForEach-Object { Write-Host "[env] $_" -ForegroundColor Green }
