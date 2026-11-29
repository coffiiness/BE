param(
    [string]$Python = 'python',
    [string]$CryptoJar,
    [string]$JclJar,
    [switch]$UseExistingContainer
)
$ErrorActionPreference = 'Stop'
$containerName = 'calfit-demo-mysql8413'
$networkName = 'calfit-demo-host-test'
if (-not $CryptoJar -or -not $JclJar) { throw 'Spring security crypto / spring-jcl jar 경로를 지정하세요.' }
$existingContainer = docker ps -aq --filter "name=^/$containerName$"
if ($existingContainer) {
    if (-not $UseExistingContainer) { throw '기존 컨테이너를 덮어쓰지 않습니다. 새 테스트 컨테이너를 준비하거나 -UseExistingContainer를 명시하세요.' }
    $containerState = docker inspect $containerName | ConvertFrom-Json
    if ($containerState.Config.Labels.'calfit.demo.test' -ne 'true') { throw '테스트 label이 없는 컨테이너는 사용하지 않습니다.' }
    $passwordEntry = $containerState.Config.Env | Where-Object { $_.StartsWith('MYSQL_ROOT_PASSWORD=') }
    $env:DEMO_DB_PASSWORD = $passwordEntry.Substring('MYSQL_ROOT_PASSWORD='.Length)
} else {
    $existingNetwork = docker network ls -q --filter "name=^$networkName$"
    if (-not $existingNetwork) {
        docker network create --label calfit.demo.test=true -o com.docker.network.bridge.enable_ip_masquerade=false $networkName | Out-Null
        if ($LASTEXITCODE -ne 0) { throw '테스트 네트워크 생성 실패' }
    }
    $networkState = docker network inspect $networkName | ConvertFrom-Json
    if ($networkState.Labels.'calfit.demo.test' -ne 'true' -or $networkState.Options.'com.docker.network.bridge.enable_ip_masquerade' -ne 'false') { throw '테스트 전용 NAT 비활성 네트워크가 아닙니다.' }
    $randomBytes = New-Object byte[] 32
    [System.Security.Cryptography.RandomNumberGenerator]::Fill($randomBytes)
    $env:MYSQL_ROOT_PASSWORD = [Convert]::ToBase64String($randomBytes)
    $env:DEMO_DB_PASSWORD = $env:MYSQL_ROOT_PASSWORD
    docker run -d --name $containerName --label calfit.demo.test=true --network $networkName -p 127.0.0.1:33384:3306 -e MYSQL_ROOT_PASSWORD -e MYSQL_DATABASE=calfit_demo_test mysql:8.4.13 | Out-Null
    $env:MYSQL_ROOT_PASSWORD = $null
    if ($LASTEXITCODE -ne 0) { throw '테스트 컨테이너 생성 실패' }
}
$env:DEMO_DB_USER = 'root'
$env:DEMO_DB_NAME = 'calfit_demo_test'
$env:DEMO_DB_HOST = '127.0.0.1'
$env:DEMO_DB_PORT = '33384'
$env:DEMO_SPRING_CRYPTO_JAR = $CryptoJar
$env:DEMO_SPRING_JCL_JAR = $JclJar
$env:PYTHONUTF8 = '1'
try {
    $ready = $false
    for ($attempt = 0; $attempt -lt 90; $attempt++) {
        docker exec $containerName sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -N -e "SELECT 1"' 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) { $ready = $true; break }
        Start-Sleep -Seconds 2
    }
    if (-not $ready) { throw 'MySQL 기동 대기 실패' }
    & $Python (Join-Path $PSScriptRoot 'test_integration.py')
    $testExit = $LASTEXITCODE
} finally {
    $env:DEMO_DB_PASSWORD = $null
    $env:DEMO_SPRING_CRYPTO_JAR = $null
    $env:DEMO_SPRING_JCL_JAR = $null
}
exit $testExit
