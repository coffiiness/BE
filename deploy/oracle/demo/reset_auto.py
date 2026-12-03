#!/usr/bin/env python3
"""CalFit 운영 시연 데이터 자동 초기화 오케스트레이터 (systemd/수동 공용).

기존 reset_operator.py / reset.py / demo.py / calfit-mysql-backup을 그대로 재사용하며,
기존 안전성 검사나 백업 보존 정책을 완화하지 않는다.
"""
import argparse
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import time

SEOUL = timezone(timedelta(hours=9))
APPROVED_DATASET = "coffininess-demo-v1"
APPROVED_TENANT = "16f608ee-c91d-5ff1-a788-da19ef49d81b"
APPROVED_HR_EMAIL = "hr.16f608eec91d@example.invalid"
APPROVED_INTERVIEWER_EMAIL = "interviewer.16f608eec91d@example.invalid"
EXPECTED_TOTAL_ROWS = 1397
EXPECTED_PRESERVED_DEMO_ROWS = 46
EXPECTED_RECREATED_ROWS = 1351
NEVER_DELETE_TABLES = frozenset({
    "workspaces", "users", "workspace_members",
    "costs", "shedlock", "payments", "invoices", "billing_keys",
})
NEVER_RECREATE_TABLES = frozenset({"workspaces", "users", "workspace_members", "user_groups"})
TRANSIENT_PEER_MESSAGE = "다른 DB 클라이언트가 연결되어 있습니다. 쓰기/백업/관리 연결을 중지하세요."
REQUIRED_BACKUP_LOG_MARKERS = (
    "MySQL dump: OK",
    "Original backup integrity: OK",
    "Backup encryption: OK",
    "Local backup saved: OK",
    "R2 upload: OK",
    "R2 download verification: OK",
    "External backup verified: OK",
    "Backup completed successfully",
)
SANITIZED_ENV_REMOVE = (
    "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH",
    "COMPOSE_FILE", "COMPOSE_PROJECT_NAME", "COMPOSE_PROFILES", "COMPOSE_ENV_FILES",
    "BACKEND_IMAGE", "DEMO_DB_PASSWORD",
)


class OrchestratorError(RuntimeError):
    def __init__(self, code, message, *, details=None):
        super().__init__(message)
        self.code = code
        self.details = details or {}


def utc_now():
    return datetime.now(timezone.utc)


def log_step(step, message):
    stamp = datetime.now(SEOUL).strftime("%Y-%m-%d %H:%M:%S KST")
    print(f"[{stamp}] [{step}] {message}", file=sys.stderr, flush=True)


def sanitized_env(extra=None):
    env = os.environ.copy()
    for key in SANITIZED_ENV_REMOVE:
        env.pop(key, None)
    if not env.get("PATH"):
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    if extra:
        env.update(extra)
    return env


def run_cmd(command, *, timeout=60, env=None, input_bytes=None, check=True):
    result = subprocess.run(
        command,
        capture_output=True,
        input=input_bytes,
        env=env if env is not None else sanitized_env(),
        timeout=timeout,
        check=False,
    )
    if check and result.returncode != 0:
        raise OrchestratorError("COMMAND_FAILED", f"명령 실행 실패: {command[0]} (exit={result.returncode})")
    return result


def docker_cmd(args, *docker_args, timeout=60, input_bytes=None, check=True):
    cmd = ["docker", "--host", args.docker_host, *docker_args]
    return run_cmd(cmd, timeout=timeout, input_bytes=input_bytes, check=check)


def compose_cmd(args, *compose_args, timeout=120, check=True):
    root = Path(args.root).resolve()
    env_prod = root / ".env.prod"
    env_image = root / ".env.image"
    compose_file = root / "docker-compose.prod.yml"
    if not env_prod.is_file() or env_prod.is_symlink() or not compose_file.is_file():
        raise OrchestratorError("CONFIG_INVALID", "운영 .env.prod 또는 docker-compose.prod.yml을 찾을 수 없습니다.")
    cmd = [
        "docker", "--host", args.docker_host, "compose",
        "--project-name", args.compose_project,
        "--project-directory", str(root),
        "--env-file", str(env_prod),
    ]
    if env_image.exists():
        if env_image.is_symlink() or not env_image.is_file():
            raise OrchestratorError("CONFIG_INVALID", ".env.image가 일반 파일이 아닙니다.")
        cmd += ["--env-file", str(env_image)]
    cmd += ["-f", str(compose_file), *compose_args]
    env = sanitized_env({"JPA_DDL_AUTO": "validate"})
    return run_cmd(cmd, timeout=timeout, env=env, check=check)


def systemd_show(unit, properties):
    if not re.fullmatch(r"[A-Za-z0-9_.@-]+\.(service|timer)", unit):
        raise OrchestratorError("CONFIG_INVALID", f"잘못된 systemd unit 이름: {unit}")
    res = run_cmd(["systemctl", "show", unit, "--property=" + ",".join(properties)], timeout=30)
    out = {}
    for line in res.stdout.decode("utf-8", errors="replace").splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            out[k] = v
    return out


def _busctl_json(bus_args, *cmd_args):
    res = run_cmd(["busctl", *bus_args, "--json=short", *cmd_args], timeout=30, check=False)
    if res.returncode != 0:
        err = res.stderr.decode("utf-8", errors="replace").strip()
        raise OrchestratorError("BACKUP_FAILED", f"busctl D-Bus 조회 실패: {err or f'exit={res.returncode}'}")
    try:
        payload = json.loads(res.stdout.decode("utf-8", errors="replace"))
    except ValueError as error:
        raise OrchestratorError("BACKUP_FAILED", "busctl JSON 출력 파싱에 실패했습니다.") from error
    if not isinstance(payload, dict):
        raise OrchestratorError("BACKUP_FAILED", "busctl JSON 출력 형식이 잘못되었습니다.")
    return payload


def _parse_dbus_invocation_id(payload):
    if payload.get("type") != "ay":
        raise OrchestratorError("BACKUP_FAILED", "D-Bus InvocationID 속성 형식이 잘못되었습니다.")
    raw = payload.get("data")
    if (not isinstance(raw, list) or len(raw) != 16 or
            any(not isinstance(b, int) or isinstance(b, bool) or not (0 <= b <= 255) for b in raw)):
        raise OrchestratorError("BACKUP_FAILED", "D-Bus InvocationID 바이트 배열이 유효하지 않습니다.")
    return bytes(raw).hex()


def systemd_service_exit_timestamp_usec(unit, expected_invocation_id, *, bus_args=()):
    """systemd D-Bus GetUnit으로 unit object path를 확인하고, 동일 InvocationID의 ExecMainExitTimestamp(usec)를 조회한다."""
    if not re.fullmatch(r"[A-Za-z0-9_.@-]+\.service", unit):
        raise OrchestratorError("CONFIG_INVALID", f"잘못된 systemd service 이름: {unit}")
    if not re.fullmatch(r"[0-9a-f]{32}", expected_invocation_id):
        raise OrchestratorError("BACKUP_FAILED", "유효한 InvocationID 형식이 아닙니다.")
    unit_res = _busctl_json(
        bus_args,
        "call",
        "org.freedesktop.systemd1",
        "/org/freedesktop/systemd1",
        "org.freedesktop.systemd1.Manager",
        "GetUnit",
        "s",
        unit,
    )
    unit_data = unit_res.get("data")
    if (unit_res.get("type") != "o" or not isinstance(unit_data, list) or len(unit_data) != 1 or
            not isinstance(unit_data[0], str) or not unit_data[0].startswith("/org/freedesktop/systemd1/unit/")):
        raise OrchestratorError("BACKUP_FAILED", f"D-Bus GetUnit으로 unit object path를 확인할 수 없습니다: {unit}")
    unit_path = unit_data[0]

    inv_before = _parse_dbus_invocation_id(
        _busctl_json(
            bus_args,
            "get-property",
            "org.freedesktop.systemd1",
            unit_path,
            "org.freedesktop.systemd1.Unit",
            "InvocationID",
        )
    )
    if inv_before != expected_invocation_id:
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 D-Bus InvocationID가 실행 기록과 일치하지 않습니다.")

    ts_res = _busctl_json(
        bus_args,
        "get-property",
        "org.freedesktop.systemd1",
        unit_path,
        "org.freedesktop.systemd1.Service",
        "ExecMainExitTimestamp",
    )
    ts_val = ts_res.get("data")
    if ts_res.get("type") != "t" or not isinstance(ts_val, int) or isinstance(ts_val, bool) or ts_val <= 0:
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 완료 시각(ExecMainExitTimestamp)을 확인할 수 없습니다.")

    inv_after = _parse_dbus_invocation_id(
        _busctl_json(
            bus_args,
            "get-property",
            "org.freedesktop.systemd1",
            unit_path,
            "org.freedesktop.systemd1.Unit",
            "InvocationID",
        )
    )
    if inv_after != expected_invocation_id:
        raise OrchestratorError("BACKUP_FAILED", "완료 시각 조회 중 백업 서비스 InvocationID가 변경되었습니다.")
    return ts_val


def parse_iso_utc(text):
    value = datetime.fromisoformat(text.replace("Z", "+00:00"))
    if value.tzinfo is None:
        raise ValueError("시간대가 없는 시각")
    return value.astimezone(timezone.utc)


def sha256_file(path):
    if path.is_symlink() or not path.is_file():
        raise OrchestratorError("BACKUP_FAILED", f"파일이 없거나 심볼릭 링크입니다: {path.name}")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def atomic_write_text(path, content, mode=0o600):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    tmp = path.with_name(f".{path.name}.{secrets.token_hex(6)}.tmp")
    with open(tmp, "w", encoding="utf-8") as stream:
        if os.name != "nt":
            os.chmod(tmp, mode)
        stream.write(content)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(tmp, path)
    if os.name != "nt":
        fd = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def read_bytes_if_exists(path):
    if not path.exists():
        return None
    if path.is_symlink() or not path.is_file():
        raise OrchestratorError("STATE_INVALID", f"상태 파일이 심볼릭 링크이거나 일반 파일이 아닙니다: {path.name}")
    return path.read_bytes()


def inspect_container(args, name):
    # Config.Env / Health.Log.Output은 비밀 노출 방지를 위해 절대 조회하지 않는다.
    template = (
        '{"Id":{{json .Id}},"RestartCount":{{json .RestartCount}},'
        '"State":{"Status":{{json .State.Status}},"Running":{{json .State.Running}},'
        '"Restarting":{{json .State.Restarting}},"StartedAt":{{json .State.StartedAt}},'
        '"FinishedAt":{{json .State.FinishedAt}},'
        '"HealthStatus":{{if .State.Health}}{{json .State.Health.Status}}{{else}}null{{end}}},'
        '"Config":{"Labels":{{json .Config.Labels}}}}'
    )
    res = docker_cmd(args, "inspect", "--format", template, name, timeout=30)
    return json.loads(res.stdout.decode("utf-8"))


def find_single_service_container(args, service_name):
    res = docker_cmd(
        args, "ps", "-aq",
        "--filter", f"label=com.docker.compose.project={args.compose_project}",
        "--filter", f"label=com.docker.compose.service={service_name}",
        timeout=30,
    )
    ids = res.stdout.decode("utf-8").split()
    if len(ids) != 1:
        raise OrchestratorError("DOCKER_STATE_INVALID",
                                f"{args.compose_project}/{service_name} 컨테이너가 정확히 1개여야 합니다(현재 {len(ids)}개).")
    return ids[0]


def list_reset_helper_containers(args):
    res = docker_cmd(args, "ps", "-aq", "--filter", "name=^/calfit-demo-reset-", timeout=30)
    return res.stdout.decode("utf-8").split()


def check_flock_free(lock_path):
    import fcntl
    path = Path(lock_path)
    if path.is_symlink() or not path.is_file():
        raise OrchestratorError("LOCK_INVALID", f"공용 잠금 파일이 없거나 심볼릭 링크입니다: {path}")
    with path.open("r") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return True
        except BlockingIOError:
            return False


def resolve_credential_path(args):
    if args.db_password_credential:
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", args.db_password_credential):
            raise OrchestratorError("CONFIG_INVALID", "잘못된 systemd credential 이름입니다.")
        cred_dir = os.environ.get("CREDENTIALS_DIRECTORY", "")
        if not cred_dir:
            raise OrchestratorError("CONFIG_INVALID", "CREDENTIALS_DIRECTORY 환경변수가 없습니다.")
        base = Path(cred_dir)
        if not base.is_absolute() or base.is_symlink() or not base.is_dir():
            raise OrchestratorError("CONFIG_INVALID", "CREDENTIALS_DIRECTORY가 유효하지 않습니다.")
        path = base / args.db_password_credential
    elif args.db_password_file:
        path = Path(args.db_password_file)
        if not path.is_absolute():
            raise OrchestratorError("CONFIG_INVALID", "--db-password-file은 절대 경로여야 합니다.")
    else:
        raise OrchestratorError("CONFIG_INVALID", "--db-password-file 또는 --db-password-credential이 필요합니다.")
    if path.is_symlink() or not path.is_file():
        raise OrchestratorError("CONFIG_INVALID", "DB 비밀번호 자격증명 파일이 없거나 심볼릭 링크입니다.")
    if os.name != "nt" and (path.stat().st_mode & 0o027):
        raise OrchestratorError("CONFIG_INVALID", "DB 비밀번호 자격증명 파일 권한이 너무 넓습니다.")
    raw = path.read_bytes()
    if len(raw) > 4096:
        raise OrchestratorError("CONFIG_INVALID", "DB 비밀번호 자격증명 파일 크기가 비정상입니다.")
    if raw.endswith(b"\r\n"):
        raw = raw[:-2]
    elif raw.endswith(b"\n"):
        raw = raw[:-1]
    if not raw or len(raw) > 512 or b"\n" in raw or b"\r" in raw or b"\x00" in raw:
        raise OrchestratorError("CONFIG_INVALID", "DB 비밀번호 자격증명 형식이 잘못되었습니다.")
    return path


def load_source_modules(source_dir):
    source = Path(source_dir).resolve()
    if source.is_symlink() or not source.is_dir():
        raise OrchestratorError("CONFIG_INVALID", "유효한 source-dir가 필요합니다.")
    for required in ("demo.py", "reset.py", "reset_operator.py", "reset_preflight.py", "safety.py", "dataset.py", "schema-contract.json"):
        target = source / required
        if target.is_symlink() or not target.is_file():
            raise OrchestratorError("CONFIG_INVALID", f"필수 파일 누락: {required}")
    source_str = str(source)
    if source_str not in sys.path:
        sys.path.insert(0, source_str)
    import dataset as dataset_mod
    import reset as reset_mod
    return dataset_mod, reset_mod


def align_mysql_healthcheck_window(args, *, max_wait=12.0):
    """MySQL 10초 Health Check 직후의 여유 구간에 맞춰 실행해 불필요한 PROCESSLIST 충돌을 줄인다.
    기존 reset.py의 PROCESSLIST 안전성 검사는 그대로 유지한다.
    """
    template = (
        '{"Interval":{{if .Config.Healthcheck}}{{json .Config.Healthcheck.Interval}}{{else}}0{{end}},'
        '"Ends":[{{if .State.Health}}{{range $i,$e := .State.Health.Log}}{{if $i}},{{end}}{{json $e.End}}{{end}}{{end}}]}'
    )
    try:
        info = json.loads(docker_cmd(args, "inspect", "--format", template, args.mysql_container, timeout=15).stdout.decode("utf-8"))
    except (OrchestratorError, ValueError, KeyError):
        return
    interval = (info.get("Interval") or 0) / 1e9
    ends = info.get("Ends") or []
    if interval < 4.0 or not ends:
        return
    last_end_raw = ends[-1]
    try:
        last_end = parse_iso_utc(last_end_raw)
    except ValueError:
        return
    elapsed = (utc_now() - last_end).total_seconds()
    # 직전 healthcheck 종료 후 0.4초 이상 지났고, 다음 주기까지 3.5초 이상 남았으면 즉시 실행
    if 0.4 <= elapsed <= interval - 3.5:
        return
    if 0.0 <= elapsed < 0.4:
        time.sleep(0.4 - elapsed)
        return
    deadline = time.monotonic() + min(max_wait, interval + 2.0)
    while time.monotonic() < deadline:
        time.sleep(0.25)
        try:
            current = json.loads(docker_cmd(args, "inspect", "--format", template, args.mysql_container, timeout=15).stdout.decode("utf-8"))
            cur_ends = current.get("Ends") or []
            if cur_ends and cur_ends[-1] != last_end_raw:
                time.sleep(0.4)
                return
        except (OrchestratorError, ValueError, KeyError):
            return


def validate_initial_state(args):
    """1단계: 고정 설정, 자격증명, 기존 manifest, 미완료 저널, 배포 pending, 잔존 helper를 확인한다."""
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", args.helper_image):
        raise OrchestratorError("CONFIG_INVALID", "helper-image는 검증된 sha256:64hex ID여야 합니다.")
    if "DEMO_DB_PASSWORD" in os.environ:
        raise OrchestratorError("CONFIG_INVALID", "DEMO_DB_PASSWORD 환경변수가 설정되어 있습니다. systemd credential만 사용하세요.")
    cred_path = resolve_credential_path(args)
    state_dir = Path(args.state_dir).resolve()
    if state_dir.is_symlink() or not state_dir.is_dir():
        raise OrchestratorError("CONFIG_INVALID", "state-dir가 유효한 디렉터리가 아닙니다.")
    manifest_path = state_dir / (APPROVED_DATASET + ".json")
    journal_path = state_dir / (APPROVED_DATASET + ".reset.json")
    lock_path = state_dir / (APPROVED_DATASET + ".lock")
    if args.maintenance_marker:
        marker_path = Path(args.maintenance_marker)
        if marker_path.exists() or marker_path.is_symlink():
            raise OrchestratorError(
                "HALT_STATE_PREEXISTING",
                f"이전 중단/재부팅 상태 파일({marker_path})이 남아 있습니다. 수동 점검 및 복구 후 제거하세요.",
            )
    if lock_path.exists() or lock_path.is_symlink():
        raise OrchestratorError("STALE_LOCK_OR_PENDING_DEPLOY",
                                "상태 파일 잠금(.lock)이 남아 있습니다. 실행 중 작업/DB 잠금 확인 후 수동 조치하세요.")
    if journal_path.exists() or journal_path.is_symlink():
        raw_journal = read_bytes_if_exists(journal_path)
        try:
            journal = json.loads(raw_journal.decode("utf-8"))
        except (ValueError, UnicodeDecodeError) as error:
            raise OrchestratorError("INCOMPLETE_JOURNAL_PREEXISTING",
                                    "기존 reset 저널이 손상되었습니다. 수동 복구 절차를 따르세요.") from error
        phase = journal.get("phase")
        if phase not in {"COMPLETED", "ROLLED_BACK"}:
            raise OrchestratorError(
                "INCOMPLETE_JOURNAL_PREEXISTING",
                f"미완료 reset 저널(phase={phase})이 존재합니다. 자동 초기화를 중단합니다. --recover로 수동 복구하세요.",
                details={"journal_phase": phase, "operation_id": journal.get("operation_id")},
            )
    raw_manifest = read_bytes_if_exists(manifest_path)
    if raw_manifest is None:
        raise OrchestratorError("STATE_INVALID", "기존 APPLIED manifest 파일이 없습니다.")
    try:
        manifest = json.loads(raw_manifest.decode("utf-8"))
    except (ValueError, UnicodeDecodeError) as error:
        raise OrchestratorError("STATE_INVALID", "기존 manifest JSON을 읽을 수 없습니다.") from error
    expected_binding = {"server_uuid": args.expected_server_uuid.lower(), "database_name": args.expected_db_name}
    actual_binding = {
        "server_uuid": str(manifest.get("binding", {}).get("server_uuid", "")).lower(),
        "database_name": manifest.get("binding", {}).get("database_name"),
    }
    if (manifest.get("phase") != "APPLIED" or
            manifest.get("dataset") != APPROVED_DATASET or
            manifest.get("tenant") != APPROVED_TENANT or
            actual_binding != expected_binding):
        raise OrchestratorError("STATE_INVALID", "기존 manifest가 승인된 APPLIED 고정 대상과 일치하지 않습니다.")
    deploy_pending = Path(args.root).resolve() / ".oracle-deploy/pending.json"
    if deploy_pending.exists() or deploy_pending.is_symlink():
        raise OrchestratorError("STALE_LOCK_OR_PENDING_DEPLOY",
                                "배포 복구 저널(.oracle-deploy/pending.json)이 남아 있습니다. 배포 상태를 먼저 복구하세요.")
    helpers = list_reset_helper_containers(args)
    if helpers:
        raise OrchestratorError("STALE_LOCK_OR_PENDING_DEPLOY",
                                f"종료되지 않은 reset helper 컨테이너가 남아 있습니다({len(helpers)}개).")
    img = json.loads(docker_cmd(args, "image", "inspect", "--format",
                                '{"Architecture":{{json .Architecture}},"Os":{{json .Os}}}',
                                args.helper_image, timeout=30).stdout.decode("utf-8"))
    if img.get("Architecture") != "arm64" or img.get("Os") != "linux":
        raise OrchestratorError("CONFIG_INVALID", "helper 이미지가 linux/arm64가 아닙니다.")
    return cred_path, raw_manifest, read_bytes_if_exists(journal_path)


def verify_backup_script_target(args):
    script = Path(args.backup_script)
    if script.is_symlink() or not script.is_file():
        raise OrchestratorError("BACKUP_FAILED", f"백업 스크립트를 찾을 수 없습니다: {script}")
    content = script.read_text(encoding="utf-8")
    if f'CONTAINER="{args.mysql_container}"' not in content:
        raise OrchestratorError("BACKUP_FAILED", "백업 스크립트의 대상 MySQL 컨테이너가 승인값과 다릅니다.")
    if f"--databases {args.expected_db_name}" not in content:
        raise OrchestratorError("BACKUP_FAILED", "백업 스크립트의 대상 DB명이 승인값과 다릅니다.")


def run_and_verify_backup(args, be_finished_at, run_id):
    """6단계: BE 중지 이후 기존 calfit-backup.service를 실행하고 산출물·무결성·R2 표식을 검증해 receipt JSON을 생성한다."""
    verify_backup_script_target(args)
    backup_dir = Path(args.backup_dir).resolve()
    if backup_dir.is_symlink() or not backup_dir.is_dir():
        raise OrchestratorError("BACKUP_FAILED", "백업 디렉터리가 유효하지 않습니다.")
    # BE 종료 시각과 백업 완료 시각의 초 단위 경계를 명확히 분리한다.
    gap = (be_finished_at + timedelta(seconds=1) - utc_now()).total_seconds()
    if gap > 0:
        time.sleep(min(gap, 2.0))
    before_markers = {p.name for p in backup_dir.glob("calfit_*.sql.gz.r2-ok") if p.is_file() and not p.is_symlink()}
    log_step("BACKUP", f"{args.backup_service} 실행 시작")
    res = run_cmd(["systemctl", "start", args.backup_service], timeout=args.backup_timeout, check=False)
    if res.returncode != 0:
        raise OrchestratorError("BACKUP_FAILED", f"{args.backup_service} 실행 실패 (exit={res.returncode})")
    props = systemd_show(args.backup_service, [
        "ActiveState", "SubState", "Result", "ExecMainCode",
        "ExecMainStatus", "ExecMainExitTimestamp", "InvocationID",
    ])
    if props.get("ActiveState") != "inactive" or props.get("Result") != "success" or props.get("ExecMainStatus") != "0":
        raise OrchestratorError(
            "BACKUP_FAILED",
            f"백업 서비스 완료 상태 검증 실패: ActiveState={props.get('ActiveState')} "
            f"Result={props.get('Result')} ExecMainStatus={props.get('ExecMainStatus')}",
        )
    if not check_flock_free(args.backup_lock):
        raise OrchestratorError("BACKUP_FAILED", "백업 완료 후에도 공용 백업 잠금이 해제되지 않았습니다.")
    invocation_id = props.get("InvocationID", "").strip()
    if not invocation_id or not re.fullmatch(r"[0-9a-f]{32}", invocation_id):
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스의 InvocationID를 확인할 수 없습니다.")
    show_exit_ts = props.get("ExecMainExitTimestamp", "").strip()
    if not show_exit_ts or show_exit_ts.lower() == "n/a":
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 완료 시각(ExecMainExitTimestamp)이 비어 있습니다.")
    exit_usec = systemd_service_exit_timestamp_usec(args.backup_service, invocation_id)
    j_res = run_cmd(
        ["journalctl", f"_SYSTEMD_INVOCATION_ID={invocation_id}", "--output=cat", "--no-pager"],
        timeout=30,
        check=False,
    )
    if j_res.returncode != 0:
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 journal 조회에 실패했습니다.")
    journal_lines = j_res.stdout.decode("utf-8", errors="replace").splitlines()
    if any("ERROR:" in line for line in journal_lines):
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 journal에 ERROR 기록이 있습니다.")
    for marker in REQUIRED_BACKUP_LOG_MARKERS:
        if not any(marker in line for line in journal_lines):
            raise OrchestratorError("BACKUP_FAILED", f"백업 성공 journal 표식 누락: {marker}")
    backup_names = []
    for line in journal_lines:
        match = re.search(r"Backup name:\s+(calfit_[0-9]{8}_[0-9]{6}\.sql\.gz)\s*$", line)
        if match:
            backup_names.append(match.group(1))
    if len(backup_names) != 1:
        raise OrchestratorError("BACKUP_FAILED", "백업 journal에서 단일 신규 백업 파일명을 확인할 수 없습니다.")
    base_name = backup_names[0]
    after_markers = {p.name for p in backup_dir.glob("calfit_*.sql.gz.r2-ok") if p.is_file() and not p.is_symlink()}
    new_markers = after_markers - before_markers
    expected_r2_marker = f"{base_name}.r2-ok"
    if new_markers != {expected_r2_marker}:
        raise OrchestratorError(
            "BACKUP_FAILED",
            f"신규 R2 성공 표식이 정확히 일치하지 않습니다(예상={expected_r2_marker}, 감지={sorted(new_markers)}).",
        )
    gz_path = backup_dir / base_name
    gz_sha_path = backup_dir / f"{base_name}.sha256"
    age_path = backup_dir / f"{base_name}.age"
    age_sha_path = backup_dir / f"{base_name}.age.sha256"
    r2_path = backup_dir / expected_r2_marker
    for p in (gz_path, gz_sha_path, age_path, age_sha_path, r2_path):
        if p.is_symlink() or not p.is_file():
            raise OrchestratorError("BACKUP_FAILED", f"신규 백업 산출물이 없거나 심볼릭 링크입니다: {p.name}")
    if gz_path.stat().st_size <= 0 or age_path.stat().st_size <= 0:
        raise OrchestratorError("BACKUP_FAILED", "신규 백업 파일 크기가 0입니다.")

    def parse_sha_file(sha_path, expected_filename):
        line = sha_path.read_text(encoding="utf-8").strip()
        match = re.fullmatch(r"([0-9a-f]{64})  (.+)", line)
        if not match or match.group(2) != expected_filename:
            raise OrchestratorError("BACKUP_FAILED", f"SHA-256 파일 형식이 잘못되었습니다: {sha_path.name}")
        return match.group(1)

    recorded_gz_sha = parse_sha_file(gz_sha_path, base_name)
    actual_gz_sha = sha256_file(gz_path)
    if recorded_gz_sha != actual_gz_sha:
        raise OrchestratorError("BACKUP_FAILED", "원본 .sql.gz SHA-256이 일치하지 않습니다.")
    recorded_age_sha = parse_sha_file(age_sha_path, f"{base_name}.age")
    actual_age_sha = sha256_file(age_path)
    if recorded_age_sha != actual_age_sha:
        raise OrchestratorError("BACKUP_FAILED", "암호화 .sql.gz.age SHA-256이 일치하지 않습니다.")
    with age_path.open("rb") as stream:
        header = stream.read(80)
    if not header.startswith((b"age-encryption.org/v1", b"-----BEGIN AGE ENCRYPTED FILE-----")):
        raise OrchestratorError("BACKUP_FAILED", "암호화 백업 파일이 올바른 age 헤더가 아닙니다.")

    now = utc_now()
    try:
        service_exit_at = datetime.fromtimestamp(exit_usec / 1_000_000, tz=timezone.utc)
    except (OverflowError, OSError, ValueError) as error:
        raise OrchestratorError("BACKUP_FAILED", "백업 서비스 완료 시각(ExecMainExitTimestamp)을 변환할 수 없습니다.") from error
    age_mtime = datetime.fromtimestamp(age_path.stat().st_mtime, tz=timezone.utc)
    r2_mtime = datetime.fromtimestamp(r2_path.stat().st_mtime, tz=timezone.utc)
    completed_at = min(now, max(service_exit_at, age_mtime, r2_mtime))
    if not (be_finished_at <= service_exit_at <= now + timedelta(seconds=5)):
        raise OrchestratorError("BACKUP_FAILED", "백업 완료 시각이 BE 종료 시각 이후가 아니거나 미래입니다.")
    if not (be_finished_at <= age_mtime <= now + timedelta(seconds=5) and
            be_finished_at <= r2_mtime <= now + timedelta(seconds=5)):
        raise OrchestratorError("BACKUP_FAILED", "백업 산출물 수정 시각이 BE 종료 시각 이후가 아닙니다.")
    if (now - completed_at) > timedelta(minutes=30):
        raise OrchestratorError("BACKUP_FAILED", "백업 완료 시각이 30분을 초과했습니다.")

    log_filename = f"reset-backup-{run_id}.log"
    receipt_filename = f"reset-receipt-{run_id}.json"
    log_path = backup_dir / log_filename
    receipt_path = backup_dir / receipt_filename
    log_content = "\n".join([
        "CALFIT_BACKUP_SUCCESS",
        f"service={args.backup_service}",
        f"invocation_id={invocation_id}",
        "service_result=success",
        "service_exit_status=0",
        f"backup_base={base_name}",
        f"artifact={base_name}.age",
        f"artifact_sha256={actual_age_sha}",
        f"raw_sha256={actual_gz_sha}",
        f"r2_marker={expected_r2_marker}",
        f"completed_at={completed_at.astimezone(SEOUL).isoformat()}",
        f"expected_server_uuid={args.expected_server_uuid.lower()}",
        f"expected_db_name={args.expected_db_name}",
        "",
    ])
    atomic_write_text(log_path, log_content, mode=0o600)
    log_sha = sha256_file(log_path)
    receipt = {
        "version": 1,
        "binding": {
            "server_uuid": args.expected_server_uuid.lower(),
            "database_name": args.expected_db_name,
        },
        "status": "SUCCESS",
        "dump_exit_code": 0,
        "age_exit_code": 0,
        "created_at": completed_at.astimezone(SEOUL).isoformat(),
        "artifact": f"/backup/{base_name}.age",
        "sha256": actual_age_sha,
        "log_file": f"/backup/{log_filename}",
        "log_sha256": log_sha,
    }
    atomic_write_text(receipt_path, json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", mode=0o600)
    return {
        "receipt_filename": receipt_filename,
        "log_filename": log_filename,
        "backup_base": base_name,
        "artifact_sha256": actual_age_sha,
        "completed_at": receipt["created_at"],
        "invocation_id": invocation_id,
    }


def run_preflight_helper(args, cred_path, mode, extra_args=None):
    """읽기 전용 ARM64 helper로 DB 세션/트랜잭션 확인 및 일반 Workspace 보존 검증을 수행한다."""
    operation = secrets.token_hex(12)
    container_name = f"calfit-demo-check-{operation}"
    source = Path(args.source_dir).resolve()
    state = Path(args.state_dir).resolve()
    create_cmd = [
        "create", "--name", container_name,
        "--label", f"calfit.demo.check.operation={operation}",
        "-i", "--pull=never", "--platform", "linux/arm64",
        "--network", f"container:{args.mysql_container}",
        "--user", f"{os.getuid()}:{os.getgid()}",
        "--read-only", "--tmpfs", "/tmp:rw,nosuid,nodev,size=64m",
        "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "128",
        "--mount", f"type=bind,source={source},target=/demo,readonly",
        "--mount", f"type=bind,source={state},target=/state,readonly",
        "-e", "DEMO_DB_HOST=127.0.0.1",
        "-e", "DEMO_DB_PORT=3306",
        "-e", f"DEMO_DB_USER={args.db_user}",
        "-e", f"DEMO_DB_NAME={args.expected_db_name}",
        "-e", "DEMO_DB_PASSWORD_STDIN=1",
        "-e", "PYTHONDONTWRITEBYTECODE=1",
        "-e", "PYTHONUTF8=1",
        args.helper_image, "python", "/demo/reset_preflight.py", mode,
        "--state-dir", "/state",
        "--expected-server-uuid", args.expected_server_uuid,
        "--expected-db-name", args.expected_db_name,
        *(extra_args or []),
    ]
    raw_pw = bytearray(cred_path.read_bytes())
    if raw_pw.endswith(b"\r\n"):
        del raw_pw[-2:]
    elif raw_pw.endswith(b"\n"):
        del raw_pw[-1:]
    try:
        docker_cmd(args, *create_cmd, timeout=30, check=True)
        payload = bytes(raw_pw) + b"\n"
        res = docker_cmd(args, "start", "--attach", "--interactive", container_name,
                         timeout=120, input_bytes=payload, check=False)
        payload = None
    finally:
        for idx in range(len(raw_pw)):
            raw_pw[idx] = 0
        docker_cmd(args, "rm", "--force", container_name, timeout=30, check=False)
    stdout_text = res.stdout.decode("utf-8", errors="replace").strip()
    parsed = None
    if stdout_text:
        try:
            parsed = json.loads(stdout_text)
        except ValueError:
            parsed = None
    return res.returncode, parsed, res.stderr.decode("utf-8", errors="replace").strip()


def run_reset_guard(args, cred_path, receipt_filename, *, apply_mode=False, as_of=None, approve_reset=None):
    """기존 reset_operator.py를 --non-interactive 모드로 호출한다."""
    operator_script = Path(args.source_dir).resolve() / "reset_operator.py"
    cmd = [
        sys.executable, str(operator_script),
        "--root", str(Path(args.root).resolve()),
        "--source-dir", str(Path(args.source_dir).resolve()),
        "--state-dir", str(Path(args.state_dir).resolve()),
        "--backup-dir", str(Path(args.backup_dir).resolve()),
        "--backup-receipt", receipt_filename,
        "--backup-lock", args.backup_lock,
        "--backup-timer", args.backup_timer,
        "--backup-service", args.backup_service,
        "--mysql-container", args.mysql_container,
        "--helper-image", args.helper_image,
        "--db-user", args.db_user,
        "--expected-server-uuid", args.expected_server_uuid,
        "--expected-db-name", args.expected_db_name,
        "--non-interactive",
        "--db-password-file", str(cred_path),
    ]
    if apply_mode:
        cmd += [
            "--as-of", as_of,
            "--confirm-workspace", APPROVED_TENANT,
            "--approve-reset", approve_reset,
            "--apply",
        ]
    else:
        cmd.append("--dry-run")
    res = run_cmd(cmd, timeout=args.reset_timeout, check=False)
    stdout_text = res.stdout.decode("utf-8", errors="replace").strip()
    stderr_text = res.stderr.decode("utf-8", errors="replace").strip()
    parsed = None
    if stdout_text:
        try:
            parsed = json.loads(stdout_text)
        except ValueError:
            parsed = None
    return res.returncode, parsed, stderr_text


def load_quota_overrides(path_str):
    if not path_str:
        return {}
    path = Path(path_str)
    if path.is_symlink() or not path.is_file():
        raise OrchestratorError("CONFIG_INVALID", "quota-overrides 파일이 없거나 심볼릭 링크입니다.")
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not all(isinstance(k, str) and isinstance(v, int) and v >= 0 for k, v in data.items()):
        raise OrchestratorError("CONFIG_INVALID", "quota-overrides JSON 형식이 잘못되었습니다.")
    return data


def validate_dry_run_policy(args, dry_run, dataset_mod, reset_mod, quota_overrides, pre_summary=None):
    """8단계: dry-run 결과를 무조건 자동 승인하지 않고 고정 대상·보존·삭제·Quota·승인 조건을 독립 검증한다."""
    if not isinstance(dry_run, dict):
        raise OrchestratorError("POLICY_REJECTED", "dry-run 출력이 유효한 JSON 객체가 아닙니다.")
    if dry_run.get("실행_가능") is not True or dry_run.get("차단_사유"):
        raise OrchestratorError("PRECHECK_REJECTED",
                                f"사전 안전성 검사 거절: {dry_run.get('차단_사유')}",
                                details={"blocked_reasons": dry_run.get("차단_사유")})
    if dry_run.get("dataset") != APPROVED_DATASET:
        raise OrchestratorError("POLICY_REJECTED", f"허용되지 않은 dataset: {dry_run.get('dataset')}")
    if dry_run.get("tenant") != APPROVED_TENANT:
        raise OrchestratorError("POLICY_REJECTED", f"허용되지 않은 Workspace UUID: {dry_run.get('tenant')}")
    expected_binding = {
        "server_uuid": args.expected_server_uuid.lower(),
        "database_name": args.expected_db_name,
    }
    actual_binding = dry_run.get("접속_대상") or {}
    if ({
        "server_uuid": str(actual_binding.get("server_uuid", "")).lower(),
        "database_name": actual_binding.get("database_name"),
    } != expected_binding):
        raise OrchestratorError("POLICY_REJECTED", "dry-run 접속 대상이 승인된 UUID/DB명과 다릅니다.")
    if dry_run.get("plan_revision") != 2:
        raise OrchestratorError("POLICY_REJECTED", f"예상 plan_revision(2)과 다릅니다: {dry_run.get('plan_revision')}")
    if dry_run.get("다른_Workspace_참조") is not False:
        raise OrchestratorError("POLICY_REJECTED", "다른 Workspace 참조가 감지되었습니다.")
    expected_accounts = {"HR": APPROVED_HR_EMAIL, "INTERVIEWER": APPROVED_INTERVIEWER_EMAIL}
    if dry_run.get("accounts") != expected_accounts:
        raise OrchestratorError("POLICY_REJECTED", "대표 시연 계정 이메일 구성이 승인값과 다릅니다.")
    as_of = dry_run.get("as_of")
    anchor = dry_run.get("anchor")
    if not isinstance(as_of, str) or not isinstance(anchor, str):
        raise OrchestratorError("POLICY_REJECTED", "dry-run의 as_of/anchor가 누락되었습니다.")
    try:
        parsed_as_of = dataset_mod.parse_as_of(as_of)
    except Exception as error:
        raise OrchestratorError("POLICY_REJECTED", "dry-run as_of 시각 형식이 잘못되었습니다.") from error
    now_seoul = datetime.now(SEOUL)
    if parsed_as_of > now_seoul or (now_seoul - parsed_as_of) > timedelta(minutes=30):
        raise OrchestratorError("POLICY_REJECTED", "dry-run as_of가 미래이거나 30분을 초과했습니다.")
    if anchor != parsed_as_of.date().isoformat():
        raise OrchestratorError("POLICY_REJECTED", "dry-run anchor 날짜와 as_of 날짜가 일치하지 않습니다.")

    expected_plan = dataset_mod.build(APPROVED_DATASET, anchor, as_of)
    expected_report = dataset_mod.report(expected_plan)
    counts = dry_run.get("counts")
    if counts != expected_report["counts"] or sum(counts.values()) != EXPECTED_TOTAL_ROWS:
        raise OrchestratorError("POLICY_REJECTED", "dry-run 기대 수량이 승인된 1,397행 계획과 다릅니다.")
    maxima = reset_mod.quota_check(expected_plan)
    for table, limit in quota_overrides.items():
        if counts.get(table, 0) > limit:
            raise OrchestratorError("POLICY_REJECTED", f"운영 Quota override 초과: {table} ({counts.get(table, 0)} > {limit})")
    for table, limit in maxima.items():
        if counts.get(table, 0) > limit:
            raise OrchestratorError("POLICY_REJECTED", f"기본 Quota 초과: {table} ({counts.get(table, 0)} > {limit})")

    current_counts = dry_run.get("현재_테이블별_수량") or {}
    deleting_counts = dry_run.get("삭제_예정") or {}
    recreating_counts = dry_run.get("재생성_예정") or {}
    preserving_counts = dry_run.get("보존_예정") or {}
    if not all(isinstance(d, dict) for d in (current_counts, deleting_counts, recreating_counts, preserving_counts)):
        raise OrchestratorError("POLICY_REJECTED", "dry-run 수량 요약 형식이 잘못되었습니다.")

    expected_recreate = {t: n for t, n in expected_report["counts"].items() if t not in NEVER_RECREATE_TABLES}
    if recreating_counts != expected_recreate:
        raise OrchestratorError("POLICY_REJECTED", "재생성 예정 테이블별 수량이 승인된 1,351행 계획과 정확히 일치하지 않습니다.")
    recreate_total = sum(recreating_counts.values())
    if recreate_total != EXPECTED_RECREATED_ROWS:
        raise OrchestratorError("POLICY_REJECTED", f"재생성 예정 행 수가 {EXPECTED_RECREATED_ROWS}이 아닙니다({recreate_total}).")
    preserved_demo_rows = sum(counts.values()) - recreate_total
    if preserved_demo_rows != EXPECTED_PRESERVED_DEMO_ROWS:
        raise OrchestratorError("POLICY_REJECTED", f"보존 시연 행 수가 {EXPECTED_PRESERVED_DEMO_ROWS}이 아닙니다({preserved_demo_rows}).")
    if not NEVER_RECREATE_TABLES.isdisjoint(recreating_counts.keys()):
        raise OrchestratorError("POLICY_REJECTED", f"보존 전용 테이블이 재생성 예정에 포함됐습니다: {sorted(NEVER_RECREATE_TABLES & set(recreating_counts))}")
    if not NEVER_DELETE_TABLES.isdisjoint(deleting_counts.keys()):
        raise OrchestratorError("POLICY_REJECTED", f"삭제 금지 테이블이 삭제 예정에 포함됐습니다: {sorted(NEVER_DELETE_TABLES & set(deleting_counts))}")
    unexpected_delete_tables = set(deleting_counts.keys()) - set(reset_mod.DELETE_ORDER)
    if unexpected_delete_tables:
        raise OrchestratorError("POLICY_REJECTED", f"allowlist 밖 삭제 테이블: {sorted(unexpected_delete_tables)}")
    preserved_demo_expected = {"workspaces": 1, "users": 20, "workspace_members": 20, "user_groups": 5}
    normal_counts = pre_summary.get("normal_row_counts") if isinstance(pre_summary, dict) else None
    for table, cur_n in current_counts.items():
        del_n = deleting_counts.get(table, 0)
        pres_n = preserving_counts.get(table)
        if not isinstance(cur_n, int) or not isinstance(del_n, int) or del_n < 0 or pres_n != cur_n - del_n:
            raise OrchestratorError("POLICY_REJECTED", f"보존/삭제 수량 산술 불일치: {table}")
        if normal_counts is not None:
            expected_pres = normal_counts.get(table, 0) + preserved_demo_expected.get(table, 0)
            if pres_n != expected_pres:
                raise OrchestratorError(
                    "POLICY_REJECTED",
                    f"테이블별 보존 예정 수량이 일반 데이터+시연 46행 기준과 다릅니다: {table} ({pres_n} != {expected_pres})",
                )
    if current_counts.get("workspaces", 0) < 1 or preserving_counts.get("workspaces") != current_counts.get("workspaces"):
        raise OrchestratorError("POLICY_REJECTED", "workspaces 보존 조건 위반")
    if preserving_counts.get("users", 0) != current_counts.get("users", -1) or preserving_counts.get("users", 0) < 20:
        raise OrchestratorError("POLICY_REJECTED", "users 보존 조건 위반")
    if (preserving_counts.get("workspace_members", 0) != current_counts.get("workspace_members", -1) or
            preserving_counts.get("workspace_members", 0) < 20):
        raise OrchestratorError("POLICY_REJECTED", "workspace_members 보존 조건 위반")
    if preserving_counts.get("user_groups", 0) < 5:
        raise OrchestratorError("POLICY_REJECTED", "기본 user_groups 5행 보존 조건 위반")
    delete_total = sum(deleting_counts.values())
    if delete_total <= 0 or delete_total > args.max_delete_rows:
        raise OrchestratorError("POLICY_REJECTED",
                                f"삭제 예정 총 행 수({delete_total})가 허용 범위(1..{args.max_delete_rows})를 벗어났습니다.")
    token = dry_run.get("승인_지문")
    if not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{64}", token):
        raise OrchestratorError("POLICY_REJECTED", "유효한 dry-run 승인 지문이 발급되지 않았습니다.")
    return {
        "as_of": as_of,
        "anchor": anchor,
        "approve_reset": token,
        "delete_total": delete_total,
        "recreate_total": recreate_total,
        "preserved_demo_rows": preserved_demo_rows,
    }


def wait_units_inactive(units, timeout_sec):
    deadline = time.monotonic() + timeout_sec
    while True:
        still_running = []
        for unit in units:
            props = systemd_show(unit, ["LoadState", "ActiveState"])
            if props.get("LoadState") != "loaded":
                raise OrchestratorError("SYSTEMD_UNIT_INVALID", f"미설치 systemd unit: {unit}")
            state = props.get("ActiveState")
            if state == "failed":
                raise OrchestratorError("DEPENDENCY_UNIT_FAILED", f"기존 서비스가 failed 상태입니다: {unit}")
            if state != "inactive":
                still_running.append(f"{unit}={state}")
        if not still_running:
            return
        if time.monotonic() >= deadline:
            raise OrchestratorError("CONCURRENT_JOB_TIMEOUT",
                                    f"진행 중 배포/백업 종료 대기 시간 초과: {', '.join(still_running)}")
        time.sleep(2)


def drain_origin_connections(args):
    deadline = time.monotonic() + args.drain_timeout
    min_wait_until = time.monotonic() + args.drain_seconds
    while True:
        active = None
        try:
            res = run_cmd(["ss", "-Htn", "state", "established", f"( sport = :{args.api_port} )"],
                          timeout=10, check=False)
            if res.returncode == 0:
                lines = [ln for ln in res.stdout.decode("utf-8", errors="replace").splitlines() if ln.strip()]
                active = len(lines)
        except OSError:
            active = None
        now = time.monotonic()
        if now >= min_wait_until and (active is None or active == 0):
            return
        if now >= deadline:
            log_step("DRAIN", f"잔여 연결 대기 상한({args.drain_timeout}s) 도달, BE graceful stop으로 진행")
            return
        time.sleep(1)


def wait_backend_healthy(args, expected_mysql_id, expected_mysql_started):
    deadline = time.monotonic() + args.be_health_timeout
    while True:
        mysql_id = find_single_service_container(args, "mysql")
        mysql_info = inspect_container(args, mysql_id)
        if mysql_id != expected_mysql_id or mysql_info["State"]["StartedAt"] != expected_mysql_started:
            raise OrchestratorError("BACKEND_HEALTH_FAILED", "MySQL 컨테이너 ID 또는 시작 시각이 변경됐습니다.")
        api_id = find_single_service_container(args, "core-api")
        api_info = inspect_container(args, api_id)
        if api_info["State"].get("Running") and api_info["State"].get("HealthStatus") == "healthy":
            act = docker_cmd(
                args, "exec", api_id,
                "curl", "--fail", "--silent", "--show-error", "--noproxy", "*", "--max-time", "10",
                f"http://127.0.0.1:{args.actuator_port}/actuator/health",
                timeout=15, check=False,
            )
            if act.returncode == 0:
                try:
                    status = json.loads(act.stdout.decode("utf-8")).get("status")
                except ValueError:
                    status = None
                if status == "UP":
                    host_health = run_cmd(
                        ["curl", "--silent", "--show-error", "--noproxy", "*",
                         "--connect-timeout", "3", "--max-time", "10",
                         "--output", "/dev/null", "--write-out", "%{http_code}",
                         f"http://127.0.0.1:{args.api_port}/health"],
                        timeout=15, check=False,
                    )
                    if host_health.returncode == 0 and host_health.stdout.decode("utf-8").strip() == "200":
                        return api_id
        if time.monotonic() >= deadline:
            raise OrchestratorError("BACKEND_HEALTH_FAILED", "BE 재시작 후 Health Check 시간 초과")
        time.sleep(3)


def check_external_health(args):
    if not args.external_health_url:
        return True
    deadline = time.monotonic() + args.external_health_timeout
    while True:
        res = run_cmd(
            ["curl", "--silent", "--show-error", "--proto", "=https", "--tlsv1.2",
             "--connect-timeout", "5", "--max-time", "15",
             "--output", "/dev/null", "--write-out", "%{http_code}",
             args.external_health_url],
            timeout=20, check=False,
        )
        if res.returncode == 0 and res.stdout.decode("utf-8").strip() == "200":
            return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(3)


def write_maintenance_marker(marker_path, payload):
    if not marker_path:
        return
    try:
        atomic_write_text(Path(marker_path), json.dumps(payload, ensure_ascii=False, indent=2) + "\n", mode=0o600)
    except OSError:
        pass


def clear_maintenance_marker(marker_path):
    if not marker_path:
        return
    try:
        Path(marker_path).unlink(missing_ok=True)
    except OSError:
        pass


def classify_apply_failure(args, pre_manifest_bytes, pre_journal_bytes, cred_path, pre_summary):
    """apply 실패 시 삭제/생성 전 실패, commit 후 상태파일 실패, 불명확 상태를 엄격히 구분한다."""
    state_dir = Path(args.state_dir).resolve()
    manifest_path = state_dir / (APPROVED_DATASET + ".json")
    journal_path = state_dir / (APPROVED_DATASET + ".reset.json")
    lock_path = state_dir / (APPROVED_DATASET + ".lock")
    lock_exists = lock_path.exists() or lock_path.is_symlink()
    helpers = list_reset_helper_containers(args)
    cur_manifest_bytes = read_bytes_if_exists(manifest_path)
    cur_journal_bytes = read_bytes_if_exists(journal_path)

    if journal_path.exists() and cur_journal_bytes != pre_journal_bytes:
        try:
            journal = json.loads(cur_journal_bytes.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return "APPLY_FAILED_AMBIGUOUS", False, {"reason": "저널 JSON 손상", "lock_exists": lock_exists}
        phase = journal.get("phase")
        if phase == "READY":
            return "APPLY_FAILED_AFTER_COMMIT", False, {
                "journal_phase": phase,
                "operation_id": journal.get("operation_id"),
                "lock_exists": lock_exists,
                "recovery_hint": "DB commit 후 상태 파일 갱신 실패 가능. BE를 재시작하지 말고 --recover --dry-run으로 판정하세요.",
            }
        if phase == "STARTED":
            return "APPLY_FAILED_BEFORE_COMMIT", False, {
                "journal_phase": phase,
                "operation_id": journal.get("operation_id"),
                "lock_exists": lock_exists,
                "recovery_hint": "DB commit 전 실패(롤백 추정). 미완료 저널이 있으므로 BE를 재시작하지 말고 --recover --dry-run으로 확인하세요.",
            }
        return "APPLY_FAILED_AMBIGUOUS", False, {
            "journal_phase": phase,
            "operation_id": journal.get("operation_id"),
            "lock_exists": lock_exists,
        }

    # 저널·manifest 바이트가 전혀 변하지 않았고, .lock/잔존 helper도 없으며, 읽기 전용 verify로 원본 DB 무결성이 증명될 때만 재시작 허용
    if (cur_manifest_bytes == pre_manifest_bytes and
            cur_journal_bytes == pre_journal_bytes and
            not lock_exists and not helpers):
        align_mysql_healthcheck_window(args)
        rc, verified, _ = run_preflight_helper(
            args, cred_path, "post-verify",
            extra_args=[
                "--expected-normal-digest", pre_summary["normal_digest"],
                "--expected-preserved-demo-digest", pre_summary["preserved_demo_digest"],
            ],
        )
        if rc == 0 and isinstance(verified, dict):
            return "APPLY_FAILED_UNTOUCHED", True, {
                "reason": "저널 기록 전 사전 거절로 DB/상태 파일 변경 없음 확인",
            }
    return "APPLY_FAILED_AMBIGUOUS", False, {
        "lock_exists": lock_exists,
        "remaining_helpers": len(helpers),
        "manifest_changed": cur_manifest_bytes != pre_manifest_bytes,
    }


def orchestrate(args):
    import fcntl
    run_id = datetime.now(SEOUL).strftime("%Y%m%dT%H%M%S") + "-" + secrets.token_hex(4)
    summary = {
        "run_id": run_id,
        "mode": "check-only" if args.check_only else ("apply" if args.apply else "dry-run"),
        "dataset": APPROVED_DATASET,
        "tenant": APPROVED_TENANT,
        "started_at": datetime.now(SEOUL).isoformat(),
        "status": "STARTED",
        "code": None,
        "be_restarted": False,
        "services_restored": False,
    }
    lock_path = Path(args.orchestrator_lock)
    if lock_path.is_symlink():
        raise OrchestratorError("LOCK_INVALID", "오케스트레이터 잠금 파일이 심볼릭 링크입니다.")
    lock_path.parent.mkdir(parents=True, exist_ok=True, mode=0o755)

    with ExitStack() as stack:
        fd = os.open(lock_path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        lock_stream = stack.enter_context(os.fdopen(fd, "r+"))
        try:
            fcntl.flock(lock_stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise OrchestratorError("LOCK_CONTENTION", "이미 다른 calfit-demo-reset 작업이 실행 중입니다.") from error

        # 1단계: 중복 실행 방지 및 기존 미완료 저널/상태/설정 확인
        log_step("STEP-1", "고정 설정, 자격증명, 기존 manifest 및 미완료 저널 확인")
        dataset_mod, reset_mod = load_source_modules(args.source_dir)
        quota_overrides = load_quota_overrides(args.quota_overrides)
        cred_path, pre_manifest_bytes, pre_journal_bytes = validate_initial_state(args)
        verify_backup_script_target(args)
        mysql_id = find_single_service_container(args, "mysql")
        mysql_info = inspect_container(args, mysql_id)
        if not mysql_info["State"].get("Running"):
            raise OrchestratorError("DOCKER_STATE_INVALID", "기존 Oracle MySQL 컨테이너가 실행 중이 아닙니다.")
        mysql_started = mysql_info["State"]["StartedAt"]
        find_single_service_container(args, "core-api")

        if args.check_only:
            summary.update(status="SUCCESS", code="CHECK_ONLY_OK", finished_at=datetime.now(SEOUL).isoformat())
            return 0, summary

        ingress_was_active = False
        ingress_stopped = False
        timers_to_restore = []
        be_stopped = False
        mutation_entered = False
        safe_to_restart_be = True
        failure_code = None
        failure_message = None
        failure_details = {}
        pre_summary = None
        stop_requested = False

        def handle_stop_signal(signum, _frame):
            nonlocal stop_requested
            stop_requested = True
            log_step("SIGNAL", f"종료 신호({signum}) 수신 — 진행 중 감독/Helper 종료를 대기하고 안전 중단합니다.")

        prev_sigterm = signal.signal(signal.SIGTERM, handle_stop_signal)

        try:
            # 2단계: 운영 점검 상태 전환 및 진행 중 요청 정리
            log_step("STEP-2", f"운영 점검 상태 전환({args.ingress_service} 중지) 및 진행 중 요청 정리")
            if args.ingress_service:
                ingress_props = systemd_show(args.ingress_service, ["LoadState", "ActiveState"])
                if ingress_props.get("LoadState") != "loaded":
                    raise OrchestratorError("SYSTEMD_UNIT_INVALID", f"ingress unit 미설치: {args.ingress_service}")
                ingress_was_active = ingress_props.get("ActiveState") in {"active", "activating", "reloading"}
                write_maintenance_marker(args.maintenance_marker, {
                    "run_id": run_id,
                    "phase": "MAINTENANCE_ACTIVE",
                    "started_at": summary["started_at"],
                    "ingress_was_active": ingress_was_active,
                })
                if ingress_was_active:
                    run_cmd(["systemctl", "stop", args.ingress_service], timeout=60)
                    wait_units_inactive([args.ingress_service], timeout_sec=60)
                    ingress_stopped = True
            drain_origin_connections(args)

            # 3단계: 기존 배포·백업 Timer 중지
            log_step("STEP-3", "기존 배포·백업 Timer 중지")
            for timer in (args.deploy_timer, args.backup_timer):
                props = systemd_show(timer, ["LoadState", "ActiveState"])
                if props.get("LoadState") != "loaded":
                    raise OrchestratorError("SYSTEMD_UNIT_INVALID", f"미설치 Timer: {timer}")
                if props.get("ActiveState") in {"active", "activating"}:
                    timers_to_restore.append(timer)
                    run_cmd(["systemctl", "stop", timer], timeout=30)
            wait_units_inactive([args.deploy_timer, args.backup_timer], timeout_sec=30)
            write_maintenance_marker(args.maintenance_marker, {
                "run_id": run_id,
                "phase": "TIMERS_STOPPED",
                "started_at": summary["started_at"],
                "ingress_was_active": ingress_was_active,
                "timers_to_restore": timers_to_restore,
            })

            # 4단계: 진행 중 배포·백업 종료 확인
            log_step("STEP-4", "진행 중 배포·백업 서비스 및 공용 잠금 해제 확인")
            wait_units_inactive([args.deploy_service, args.backup_service], timeout_sec=args.wait_jobs_timeout)
            deploy_lock = Path(args.root).resolve() / ".oracle-deploy/lock"
            deadline = time.monotonic() + args.wait_jobs_timeout
            while not (check_flock_free(deploy_lock) and check_flock_free(args.backup_lock)):
                if time.monotonic() >= deadline:
                    raise OrchestratorError("CONCURRENT_JOB_TIMEOUT", "배포 또는 백업 공용 flock 해제 대기 시간 초과")
                time.sleep(2)
            if (Path(args.root).resolve() / ".oracle-deploy/pending.json").exists():
                raise OrchestratorError("STALE_LOCK_OR_PENDING_DEPLOY",
                                        "직전 배포가 pending 상태입니다. 자동 초기화를 중단합니다.")

            # 5단계: BE 중지 및 DB 연결·트랜잭션 확인
            log_step("STEP-5", "BE 중지 및 DB 연결·트랜잭션·보존 기준 스냅샷 확인")
            compose_cmd(args, "stop", "-t", str(args.be_stop_timeout), "core-api",
                        timeout=args.be_stop_timeout + 60)
            be_stopped = True
            api_id = find_single_service_container(args, "core-api")
            api_info = inspect_container(args, api_id)
            if (api_info["State"].get("Status") != "exited" or
                    api_info["State"].get("Running") or api_info["State"].get("Restarting")):
                raise OrchestratorError("BACKEND_STOP_FAILED", "BE 컨테이너가 완전히 종료되지 않았습니다.")
            be_finished_at = parse_iso_utc(api_info["State"]["FinishedAt"])

            # DB 활성 연결/트랜잭션/shedlock 정리 확인 (최대 precheck_drain_timeout 대기)
            db_deadline = time.monotonic() + args.db_drain_timeout
            while True:
                align_mysql_healthcheck_window(args)
                rc, pre_data, pre_err = run_preflight_helper(args, cred_path, "pre-check")
                if rc == 0 and isinstance(pre_data, dict) and pre_data.get("ready_for_backup") is True:
                    pre_summary = pre_data
                    break
                if rc == 2 and time.monotonic() < db_deadline:
                    log_step("STEP-5", "DB 연결/트랜잭션/shedlock 정리 대기 후 재확인")
                    time.sleep(2)
                    continue
                raise OrchestratorError(
                    "PRECHECK_REJECTED",
                    f"DB 연결/트랜잭션/shedlock 확인 실패 (exit={rc}): {pre_err[:200]}",
                    details=pre_data or {},
                )
            summary["pre_check"] = {
                "normal_workspace_count": pre_summary["normal_workspace_count"],
                "preserved_demo_count": pre_summary["preserved_demo_count"],
                "normal_digest": pre_summary["normal_digest"],
                "preserved_demo_digest": pre_summary["preserved_demo_digest"],
            }

            # 6단계: 신규 DB 백업 생성 및 검증
            log_step("STEP-6", "신규 DB 백업 실행 및 무결성·R2 표식·receipt 생성")
            backup_info = run_and_verify_backup(args, be_finished_at, run_id)
            summary["backup"] = backup_info

            # 7단계: 기존 Reset Guard dry-run
            log_step("STEP-7", "기존 Reset Guard 비대화형 dry-run 실행")
            dry_run_data = None
            dry_run_rc = 1
            for attempt in range(1, args.healthcheck_retries + 2):
                align_mysql_healthcheck_window(args)
                dry_run_rc, dry_run_data, dry_run_err = run_reset_guard(
                    args, cred_path, backup_info["receipt_filename"], apply_mode=False,
                )
                if dry_run_rc == 0:
                    break
                if (dry_run_rc == 2 and isinstance(dry_run_data, dict) and
                        dry_run_data.get("실행_가능") is False and
                        dry_run_data.get("차단_사유") == [TRANSIENT_PEER_MESSAGE] and
                        attempt <= args.healthcheck_retries):
                    log_step("STEP-7", f"MySQL Health Check 일시 충돌 가능성으로 dry-run 재시도({attempt}/{args.healthcheck_retries})")
                    time.sleep(1.5)
                    continue
                if dry_run_rc == 2 and isinstance(dry_run_data, dict):
                    raise OrchestratorError(
                        "PRECHECK_REJECTED",
                        f"Reset Guard dry-run 사전 검사 거절: {dry_run_data.get('차단_사유')}",
                        details={"blocked_reasons": dry_run_data.get("차단_사유")},
                    )
                raise OrchestratorError("DRY_RUN_ERROR", f"Reset Guard dry-run 오류 (exit={dry_run_rc}): {dry_run_err[:200]}")

            # 8단계: 고정 Workspace, 보존 범위, 삭제 범위, Quota 및 승인 조건 검증
            log_step("STEP-8", "고정 대상·보존 범위(46행)·삭제 범위·Quota 정책 검증")
            approved = validate_dry_run_policy(args, dry_run_data, dataset_mod, reset_mod, quota_overrides,
                                               pre_summary=pre_summary)
            summary["policy_gate"] = {
                "as_of": approved["as_of"],
                "anchor": approved["anchor"],
                "delete_total": approved["delete_total"],
                "recreate_total": approved["recreate_total"],
                "preserved_demo_rows": approved["preserved_demo_rows"],
            }

            if stop_requested:
                raise OrchestratorError("STOP_SIGNAL_RECEIVED", "apply 진입 전 종료 신호를 수신해 안전 중단합니다.")

            if not args.apply:
                log_step("DRY-RUN", "dry-run 및 정책 검증 통과 (--apply 미지정으로 실제 초기화 생략)")
                summary["code"] = "DRY_RUN_OK"
            else:
                # 9단계: 기존 Guard를 통한 reset apply
                log_step("STEP-9", "기존 Reset Guard 비대화형 reset apply 실행")
                mutation_entered = True
                safe_to_restart_be = False
                write_maintenance_marker(args.maintenance_marker, {
                    "run_id": run_id,
                    "phase": "APPLY_IN_PROGRESS",
                    "started_at": summary["started_at"],
                    "as_of": approved["as_of"],
                    "receipt": backup_info["receipt_filename"],
                    "ingress_was_active": ingress_was_active,
                    "timers_to_restore": timers_to_restore,
                })
                align_mysql_healthcheck_window(args)
                apply_rc, apply_data, apply_err = run_reset_guard(
                    args, cred_path, backup_info["receipt_filename"],
                    apply_mode=True,
                    as_of=approved["as_of"],
                    approve_reset=approved["approve_reset"],
                )
                if apply_rc != 0 or not isinstance(apply_data, dict):
                    f_code, can_restart, f_details = classify_apply_failure(
                        args, pre_manifest_bytes, pre_journal_bytes, cred_path, pre_summary,
                    )
                    safe_to_restart_be = can_restart
                    raise OrchestratorError(
                        f_code,
                        f"reset apply 실패 (exit={apply_rc}): {apply_err[:200]}",
                        details=f_details,
                    )
                if (apply_data.get("보존_행") != EXPECTED_PRESERVED_DEMO_ROWS or
                        sum((apply_data.get("counts") or {}).values()) != EXPECTED_TOTAL_ROWS):
                    safe_to_restart_be = False
                    raise OrchestratorError("POST_VERIFY_FAILED", "apply 반환 수량이 승인 기준(46 보존 / 1,397 합계)과 다릅니다.")
                summary["apply"] = {
                    "보존_행": apply_data.get("보존_행"),
                    "삭제_행": apply_data.get("삭제_행"),
                    "총_행수": sum((apply_data.get("counts") or {}).values()),
                    "as_of": apply_data.get("as_of"),
                    "anchor": apply_data.get("anchor"),
                }

                # 10단계: 초기화 결과와 일반 Workspace 데이터 보존 확인
                log_step("STEP-10", "초기화 결과(demo verify) 및 일반 Workspace·보존 46행 스냅샷 비교")
                align_mysql_healthcheck_window(args)
                v_rc, v_data, v_err = run_preflight_helper(
                    args, cred_path, "post-verify",
                    extra_args=[
                        "--expected-normal-digest", pre_summary["normal_digest"],
                        "--expected-preserved-demo-digest", pre_summary["preserved_demo_digest"],
                    ],
                )
                if v_rc != 0 or not isinstance(v_data, dict):
                    safe_to_restart_be = False
                    raise OrchestratorError(
                        "POST_VERIFY_FAILED",
                        f"초기화 후 검증 또는 일반 Workspace 보존 검증 실패 (exit={v_rc}): {v_err[:200]}",
                    )
                summary["post_verify"] = {
                    "총_행수": v_data.get("총_행수"),
                    "normal_workspace_count": v_data.get("normal_workspace_count"),
                    "preserved_demo_count": v_data.get("preserved_demo_count"),
                    "normal_digest_matched": v_data.get("normal_digest") == pre_summary["normal_digest"],
                    "preserved_demo_digest_matched": v_data.get("preserved_demo_digest") == pre_summary["preserved_demo_digest"],
                }
                safe_to_restart_be = True
                summary["code"] = "SUCCESS"
        except OrchestratorError as error:
            failure_code = error.code
            failure_message = str(error)
            failure_details = error.details
            log_step("ERROR", f"[{failure_code}] {failure_message}")
        except Exception as error:
            failure_code = "UNEXPECTED_ERROR"
            failure_message = f"{type(error).__name__}: 예기치 못한 오류"
            if mutation_entered:
                safe_to_restart_be = False
            log_step("ERROR", f"[{failure_code}] {failure_message}")
        finally:
            signal.signal(signal.SIGTERM, prev_sigterm)

        # 11단계 & 12단계: 안전한 경우에만 BE 재시작 및 운영 경로·Timer 복원
        if safe_to_restart_be:
            try:
                if be_stopped:
                    log_step("STEP-11", "BE 재시작 및 내부/호스트 Health Check 확인")
                    compose_cmd(args, "start", "core-api", timeout=120)
                    wait_backend_healthy(args, mysql_id, mysql_started)
                    summary["be_restarted"] = True
                log_step("STEP-12", "영구 중단 가드 해제 및 운영 경로(ingress)·기존 Timer 복원")
                # BE 정상 확인 이후에만 halt.state를 제거해 drop-in ConditionPathExists를 해제한다.
                clear_maintenance_marker(args.maintenance_marker)
                if ingress_stopped and ingress_was_active:
                    run_cmd(["systemctl", "start", args.ingress_service], timeout=60)
                    if systemd_show(args.ingress_service, ["ActiveState"]).get("ActiveState") != "active":
                        raise OrchestratorError("RESTORE_FAILED", f"{args.ingress_service} 복원 실패")
                    ext_ok = check_external_health(args)
                    summary["external_health_ok"] = ext_ok
                    if not ext_ok:
                        log_step("WARN", "외부 HTTPS health 확인 시간 초과 (내부 health 및 tunnel active 상태는 정상)")
                for timer in timers_to_restore:
                    run_cmd(["systemctl", "start", timer], timeout=30)
                    if systemd_show(timer, ["ActiveState"]).get("ActiveState") != "active":
                        raise OrchestratorError("RESTORE_FAILED", f"Timer 복원 실패: {timer}")
                summary["services_restored"] = True
            except OrchestratorError as restore_error:
                if failure_code is None:
                    failure_code = restore_error.code
                    failure_message = str(restore_error)
                    failure_details = restore_error.details
                else:
                    failure_details["restore_error"] = f"{restore_error.code}: {restore_error}"
                write_maintenance_marker(args.maintenance_marker, {
                    "run_id": run_id,
                    "phase": "RESTORE_FAILED",
                    "code": failure_code,
                    "message": failure_message,
                    "be_restarted": summary["be_restarted"],
                    "timers_to_restore": timers_to_restore,
                    "ingress_was_active": ingress_was_active,
                })
                log_step("ERROR", f"[{restore_error.code}] 서비스 복원 중단: {restore_error}")
        else:
            write_maintenance_marker(args.maintenance_marker, {
                "run_id": run_id,
                "phase": "HALTED_MANUAL_RECOVERY_REQUIRED",
                "code": failure_code,
                "message": failure_message,
                "details": failure_details,
                "be_stopped": be_stopped,
                "ingress_was_active": ingress_was_active,
                "timers_to_restore": timers_to_restore,
            })
            log_step(
                "HALT",
                "미완료 저널 또는 DB 상태 불명확으로 BE·ingress·Timer를 자동 재시작하지 않습니다. "
                "AUTO-RESET-RECOVERY.md 절차 및 `journalctl -u calfit-demo-reset.service`를 확인하세요.",
            )

        summary["finished_at"] = datetime.now(SEOUL).isoformat()
        if failure_code is not None:
            summary.update(status="FAILED", code=failure_code, message=failure_message, details=failure_details)
            return (2 if failure_code in {"PRECHECK_REJECTED", "POLICY_REJECTED"} else 1), summary
        summary["status"] = "SUCCESS"
        return 0, summary


def build_parser():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--root", default="/opt/calfit/BE")
    p.add_argument("--source-dir", default="/opt/calfit-demo")
    p.add_argument("--state-dir", default="/opt/calfit-demo-state")
    p.add_argument("--backup-dir", default="/var/backups/calfit/mysql")
    p.add_argument("--backup-lock", default="/run/lock/calfit-mysql-backup.lock")
    p.add_argument("--backup-script", default="/usr/local/sbin/calfit-mysql-backup")
    p.add_argument("--backup-timer", default="calfit-backup.timer")
    p.add_argument("--backup-service", default="calfit-backup.service")
    p.add_argument("--deploy-timer", default="calfit-deploy.timer")
    p.add_argument("--deploy-service", default="calfit-deploy.service")
    p.add_argument("--ingress-service", default="cloudflared.service")
    p.add_argument("--compose-project", default="calfit-oracle")
    p.add_argument("--mysql-container", default="calfit-oracle-mysql-1")
    p.add_argument("--helper-image", required=True)
    p.add_argument("--db-user", default="calfit_demo_operator")
    secret = p.add_mutually_exclusive_group(required=True)
    secret.add_argument("--db-password-file")
    secret.add_argument("--db-password-credential")
    p.add_argument("--expected-server-uuid", required=True)
    p.add_argument("--expected-db-name", default="calfit")
    p.add_argument("--orchestrator-lock", default="/run/lock/calfit-demo-reset.lock")
    p.add_argument("--maintenance-marker", default="/var/lib/calfit-demo-reset/halt.state")
    p.add_argument("--docker-host", default="unix:///var/run/docker.sock")
    p.add_argument("--api-port", type=int, default=8080)
    p.add_argument("--actuator-port", type=int, default=8081)
    p.add_argument("--external-health-url", default="https://api.calfit.co.kr/health")
    p.add_argument("--external-health-timeout", type=int, default=30)
    p.add_argument("--quota-overrides")
    p.add_argument("--max-delete-rows", type=int, default=5000)
    p.add_argument("--drain-seconds", type=int, default=10)
    p.add_argument("--drain-timeout", type=int, default=30)
    p.add_argument("--wait-jobs-timeout", type=int, default=300)
    p.add_argument("--be-stop-timeout", type=int, default=45)
    p.add_argument("--db-drain-timeout", type=int, default=30)
    p.add_argument("--backup-timeout", type=int, default=600)
    p.add_argument("--reset-timeout", type=int, default=300)
    p.add_argument("--be-health-timeout", type=int, default=180)
    p.add_argument("--healthcheck-retries", type=int, default=2)
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--check-only", action="store_true", help="서비스 중단 없이 설정·저널·잠금만 점검")
    mode.add_argument("--dry-run", action="store_true", help="점검~dry-run·정책 검증까지 수행 후 복원 (기본값)")
    mode.add_argument("--apply", action="store_true", help="12단계 전체 자동 초기화 실행")
    return p


def main():
    args = build_parser().parse_args()
    try:
        code, summary = orchestrate(args)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return code
    except OrchestratorError as error:
        payload = {
            "status": "FAILED",
            "code": error.code,
            "message": str(error),
            "details": error.details,
        }
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 1


if __name__ == "__main__":
    sys.exit(main())
