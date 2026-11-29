param([string]$Image = 'calfit-demo-python:arm64')
$ErrorActionPreference = 'Stop'
$testContainer = 'calfit-demo-mysql8413'
$testInfo = docker inspect $testContainer | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $testInfo.Config.Labels.'calfit.demo.test' -ne 'true' -or -not $testInfo.State.Running) { throw '실행 중인 전용 로컬 테스트 MySQL만 허용합니다.' }
$imageInfo = docker image inspect $Image | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $imageInfo.Architecture -ne 'arm64') { throw '사전 준비된 ARM64 Python helper 이미지가 필요합니다.' }
$serverId = (docker exec $testContainer sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -N -e "SELECT @@server_uuid"').Trim()
if ($LASTEXITCODE -ne 0 -or $serverId -notmatch '^[0-9a-f-]{36}$') { throw '로컬 테스트 서버 UUID 확인 실패' }
$smokeState = Join-Path $PSScriptRoot ('.state/arm64-helper-' + $serverId)
New-Item -ItemType Directory -Force -Path $smokeState | Out-Null
$secretEntry = $testInfo.Config.Env | Where-Object { $_.StartsWith('MYSQL_ROOT_PASSWORD=') }
$env:DEMO_DB_PASSWORD = $secretEntry.Substring('MYSQL_ROOT_PASSWORD='.Length)
try {
    docker run --rm --platform linux/arm64 --label calfit.demo.test=true --network "container:$testContainer" --read-only --tmpfs /tmp:rw,nosuid,nodev,size=64m --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --mount "type=bind,source=$PSScriptRoot,target=/demo,readonly" --mount "type=bind,source=$smokeState,target=/state" -e PYTHONDONTWRITEBYTECODE=1 -e PYTHONUTF8=1 -e DEMO_DB_PASSWORD -e DEMO_DB_HOST=127.0.0.1 -e DEMO_DB_PORT=3306 -e DEMO_DB_NAME=calfit_demo_test -e DEMO_DB_USER=root $Image python /demo/test_arm64_helper.py apply --dataset arm64-helper-smoke-v1 --state-dir /state --expected-server-uuid $serverId --expected-db-name calfit_demo_test
    if ($LASTEXITCODE -ne 0) { throw 'ARM64 helper 왕복 검사 실패' }
} finally {
    $env:DEMO_DB_PASSWORD = $null
}
