param([string[]] $MavenArgs = @(), [switch] $AdmissionBenchmark, [switch] $WithRocketMq, [string] $RocketMqHome, [string] $BuildDirectory = "target/vue-task-verification")

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$mysqlBin = Split-Path (Get-Command mysqld.exe).Source
$mysqlBase = Split-Path $mysqlBin
$daemon = Join-Path $mysqlBin 'mysqld.exe'
$client = Join-Path $mysqlBin 'mysql.exe'
$maven = Join-Path $root 'mvnw.cmd'
$buildPath = [IO.Path]::GetFullPath((Join-Path $root $BuildDirectory))
$allowedBuildRoot = (Join-Path $root 'target') + [IO.Path]::DirectorySeparatorChar
if (-not $buildPath.StartsWith($allowedBuildRoot, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'BuildDirectory must be a child of the repository target directory; clean must not delete prior evidence.'
}
$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$suffix = [Guid]::NewGuid().ToString('N')
$runDir = Join-Path $tempRoot "webforge-test-$suffix"
$dataDir = Join-Path $runDir 'data'
$schema = "web_forge_vue_task_test_$suffix"
$server = $null
$previous = @{}
foreach ($name in @('JAVA_HOME','VUE_TASK_TEST_MYSQL_URL','VUE_TASK_TEST_MYSQL_USER',
        'VUE_TASK_TEST_MYSQL_PASSWORD','VUE_TASK_TEST_REDIS_SERVER','VUE_BUILD_TEST_MODULES','VUE_BUILD_PROCESS_TESTS',
        'VUE_MQ_TEST_NAMESERVER','VUE_MQ_TEST_HOME','VUE_MQ_TEST_SUFFIX','VUE_BUILD_SMOKE_OUTPUT')) {
    $previous[$name] = [Environment]::GetEnvironmentVariable($name)
}

Push-Location $root
try {
    $env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
    $env:VUE_MQ_TEST_NAMESERVER = $null
    $env:VUE_MQ_TEST_HOME = $null
    $env:VUE_MQ_TEST_SUFFIX = $null
    if ($WithRocketMq -or $RocketMqHome) {
        if ($AdmissionBenchmark) { throw 'Run the admission benchmark and the broker suite separately.' }
        if (-not $RocketMqHome) {
            $release = 'rocketmq-all-5.3.3-bin-release'
            $zip = Join-Path $root "target/tooling/rocketmq-5.3.3/$release.zip"
            $distribution = Join-Path $runDir 'distribution'
            New-Item -ItemType Directory -Path $distribution | Out-Null
            if (-not (Test-Path -LiteralPath $zip -PathType Leaf)) {
                $zip = Join-Path $distribution "$release.zip"
                Invoke-WebRequest -Uri "https://archive.apache.org/dist/rocketmq/5.3.3/$release.zip" -OutFile $zip
            }
            $sha512 = 'A6C6A15EEDF12820D487CB91047A7F30E4C9522D698C8844DB5C34FA3096B3A4FB69E208EF04CE767BA7890461C97E4F2B3771620AA8A8BE7B287FC210828DBE'
            if ((Get-FileHash -LiteralPath $zip -Algorithm SHA512).Hash -ne $sha512) {
                throw 'RocketMQ 5.3.3 archive checksum mismatch.'
            }
            [IO.Compression.ZipFile]::ExtractToDirectory($zip, $distribution)
            $RocketMqHome = Join-Path $distribution $release
        }
        $homePath = (Resolve-Path -LiteralPath $RocketMqHome).Path
        if (-not (Test-Path -LiteralPath (Join-Path $homePath 'lib/rocketmq-broker-5.3.3.jar') -PathType Leaf)) {
            throw 'RocketMqHome must be the extracted Apache RocketMQ 5.3.3 binary distribution.'
        }
        $env:VUE_MQ_TEST_HOME = $homePath
        $env:VUE_MQ_TEST_SUFFIX = $suffix.Substring(0,12)
    }
    $env:VUE_BUILD_SMOKE_OUTPUT = $null
    if (-not $env:VUE_TASK_TEST_REDIS_SERVER) {
        $redisServer = Get-Command redis-server.exe -ErrorAction SilentlyContinue
        if ($redisServer) { $env:VUE_TASK_TEST_REDIS_SERVER = $redisServer.Source }
        elseif (-not $AdmissionBenchmark) { throw 'Redis integration tests require redis-server.exe on PATH or VUE_TASK_TEST_REDIS_SERVER.' }
    }
    $modules = Join-Path $root 'web-forge-frontend/node_modules'
    if ((Test-Path (Join-Path $modules 'vite/bin/vite.js')) -and (Get-Command npm.cmd -ErrorAction SilentlyContinue)) {
        $env:VUE_BUILD_TEST_MODULES = $modules
        $env:VUE_BUILD_PROCESS_TESTS = 'true'
    }
    if (-not $AdmissionBenchmark -and -not $env:VUE_BUILD_TEST_MODULES) {
        throw 'Install frontend dependencies and put node/npm on PATH before integration verification.'
    }
    New-Item -ItemType Directory $dataDir | Out-Null
    & $daemon --no-defaults --initialize-insecure "--basedir=$mysqlBase" "--datadir=$dataDir" --console
    if ($LASTEXITCODE -ne 0) { throw 'Temporary MySQL initialization failed' }
    $probe = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $probe.Start()
    $port = $probe.LocalEndpoint.Port
    $probe.Stop()
    $server = Start-Process -FilePath $daemon -WindowStyle Hidden -PassThru -ArgumentList @(
        '--no-defaults', "--basedir=`"$mysqlBase`"", "--datadir=`"$dataDir`"", "--port=$port",
        '--bind-address=127.0.0.1', '--mysqlx=OFF', '--console'
    ) -RedirectStandardError (Join-Path $runDir 'mysql.log')
    $connection = @('--no-defaults','--protocol=TCP','--host=127.0.0.1',"--port=$port",'--user=root','--skip-password')
    $ready = $false
    for ($attempt = 0; $attempt -lt 150 -and -not $server.HasExited; $attempt++) {
        # Verify the server owns this run's directory before creating the test schema.
        $actual = & $client @connection --connect-timeout=1 --batch --raw --skip-column-names '--execute=SELECT @@datadir' 2>$null
        if ($LASTEXITCODE -eq 0 -and [IO.Path]::GetFullPath($actual).TrimEnd('\','/') -eq $dataDir) {
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 200
    }
    if (-not $ready) { throw "Temporary MySQL failed to start. $(Get-Content (Join-Path $runDir 'mysql.log') -Tail 3)" }
    & $client @connection "--execute=CREATE DATABASE $schema CHARACTER SET utf8mb4"
    if ($LASTEXITCODE -ne 0) { throw 'Test schema creation failed' }
    $env:VUE_TASK_TEST_MYSQL_URL = "jdbc:mysql://127.0.0.1:${port}/${schema}?allowPublicKeyRetrieval=true&useSSL=false"
    $env:VUE_TASK_TEST_MYSQL_USER = 'root'
    $env:VUE_TASK_TEST_MYSQL_PASSWORD = $null
    $testArgs = @()
    if ($AdmissionBenchmark) { $testArgs += '-Dtest=VueAdmissionBenchmark' }
    if ($env:VUE_MQ_TEST_HOME) { $testArgs += "-Drocketmq.log.root=$(Join-Path $runDir 'client-logs')" }
    if (-not $AdmissionBenchmark) {
        $checkArgs = @('scripts/check-integration-env.mjs')
        if ($env:VUE_MQ_TEST_HOME) { $checkArgs += '--with-rocketmq' }
        & node @checkArgs
        if ($LASTEXITCODE -ne 0) { throw 'Declared integration prerequisites are missing' }
    }
    & $maven '-s' (Join-Path $root '.mvn/settings-ci.xml') '-B' @MavenArgs @testArgs "-Dwebforge.build.directory=$buildPath" '-Pvue-task-reliability' 'clean' 'verify'
    if ($LASTEXITCODE -ne 0) { throw 'Vue task reliability tests failed' }
    if ($AdmissionBenchmark) { & (Join-Path $root 'benchmarks/vue/admission/report.ps1') }
    else {
        $reportArgs = @('scripts/check-test-reports.mjs', '--require-external', '--reports-dir', (Join-Path $buildPath 'surefire-reports'))
        if ($env:VUE_MQ_TEST_HOME) { $reportArgs += '--with-rocketmq' }
        & node @reportArgs
        if ($LASTEXITCODE -ne 0) { throw 'Integration reports have missing or unexpectedly skipped coverage' }
    }
} finally {
    try {
        if ($server -and -not $server.HasExited) {
            if ($ready) { & (Join-Path $mysqlBin 'mysqladmin.exe') @connection shutdown }
            if (-not $server.WaitForExit(5000)) {
                $server.Kill()
                $server.WaitForExit()
            }
        }
        if (Test-Path -LiteralPath $runDir) {
            $actualDir = (Resolve-Path -LiteralPath $runDir).Path
            if ((Split-Path $actualDir -Parent) -eq $tempRoot.TrimEnd('\','/') -and
                (Split-Path $actualDir -Leaf) -eq "webforge-test-$suffix") {
                Remove-Item -LiteralPath $actualDir -Recurse -Force
            }
        }
    } finally {
        foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name]) }
        Pop-Location
    }
}
