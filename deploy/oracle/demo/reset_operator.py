#!/usr/bin/env python3
"""Oracle 호스트에서 실행하는 reset 전용 guard. 서비스 제어/백업 실행은 하지 않는다."""
import argparse
from contextlib import ExitStack
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tempfile
import time


def checked(command):
    result = subprocess.run(command, capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise RuntimeError("점검 명령 실패: " + command[0])
    return result.stdout


def stopped_unit(name):
    if not re.fullmatch(r"[A-Za-z0-9_.@-]+\.(service|timer)", name):
        raise RuntimeError("잘못된 systemd unit 이름")
    fields = dict(line.split("=", 1) for line in checked(
        ["systemctl", "show", name, "--property=LoadState,ActiveState"]).splitlines() if "=" in line)
    if fields.get("LoadState") != "loaded" or fields.get("ActiveState") != "inactive":
        raise RuntimeError("중지되지 않았거나 미확인인 systemd unit: " + name)


def inspect_one(name):
    # Config.Env/health 로그에는 운영 비밀이 있을 수 있으므로 필요한 메타데이터만 요청한다.
    template = ('{"Id":{{json .Id}},"RestartCount":{{json .RestartCount}},'
                '"State":{"Status":{{json .State.Status}},"Running":{{json .State.Running}},'
                '"Restarting":{{json .State.Restarting}},"StartedAt":{{json .State.StartedAt}},'
                '"FinishedAt":{{json .State.FinishedAt}}},'
                '"Config":{"Labels":{{json .Config.Labels}}}}')
    return json.loads(checked(["docker", "inspect", "--format", template, name]))


def maintenance_proof(args):
    for unit in ("calfit-deploy.timer", "calfit-deploy.service", args.backup_timer, args.backup_service):
        stopped_unit(unit)
    candidates = checked(["docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=calfit-oracle",
                          "--filter", "label=com.docker.compose.service=core-api"]).split()
    if len(candidates) != 1:
        raise RuntimeError("기존 calfit-oracle core-api 컨테이너가 정확히 하나여야 합니다.")
    backend = inspect_one(candidates[0])
    labels = backend.get("Config", {}).get("Labels", {})
    state = backend["State"]
    if (labels.get("com.docker.compose.project") != "calfit-oracle" or
            labels.get("com.docker.compose.service") != "core-api" or
            state.get("Status") != "exited" or state.get("Running") or state.get("Restarting")):
        raise RuntimeError("BE가 완전히 종료되지 않았습니다. HTTP/SSE/스케줄러가 중지되어야 합니다.")
    finished = datetime.fromisoformat(state["FinishedAt"].replace("Z", "+00:00"))
    checked_at = datetime.now(timezone.utc)
    started = datetime.fromisoformat(state["StartedAt"].replace("Z", "+00:00"))
    if finished.tzinfo is None or started.tzinfo is None or not started <= finished <= checked_at:
        raise RuntimeError("BE 실행/종료 시각이 잘못되었습니다.")
    if not args.recover and (checked_at - finished).total_seconds() > 1800:
        raise RuntimeError("신규 reset은 30분 이내의 BE 종료 시각이 필요합니다.")
    mysql = inspect_one(args.mysql_container)
    labels = mysql.get("Config", {}).get("Labels", {})
    if (labels.get("com.docker.compose.project") != "calfit-oracle" or
            labels.get("com.docker.compose.service") != "mysql" or not mysql["State"].get("Running")):
        raise RuntimeError("기존 Oracle MySQL 컨테이너가 아닙니다.")
    return dict(version=2, dataset="coffininess-demo-v1", tenant="16f608ee-c91d-5ff1-a788-da19ef49d81b",
                binding=dict(server_uuid=args.expected_server_uuid, database_name=args.expected_db_name),
                started_at=finished.isoformat(), checked_at=checked_at.isoformat(),
                backend=dict(id=backend["Id"], started_at=started.isoformat(), restart_count=backend["RestartCount"]),
                backend_stopped=True, schedulers_stopped=True, sse_closed=True,
                deployment_lock=True, backup_lock=True)


def resolve_password_path(args):
    non_interactive = bool(getattr(args, "non_interactive", False))
    pw_file = getattr(args, "db_password_file", None)
    pw_cred = getattr(args, "db_password_credential", None)
    if not non_interactive:
        if pw_file or pw_cred:
            raise RuntimeError("비밀번호 파일/자격증명 옵션은 --non-interactive와 함께 사용해야 합니다.")
        return None
    if bool(pw_file) == bool(pw_cred):
        raise RuntimeError("--non-interactive에는 --db-password-file 또는 --db-password-credential 중 하나가 필요합니다.")
    if "DEMO_DB_PASSWORD" in os.environ:
        raise RuntimeError("비대화형 모드에서는 DEMO_DB_PASSWORD 환경변수를 사용할 수 없습니다.")
    if pw_cred:
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", pw_cred):
            raise RuntimeError("잘못된 systemd credential 이름입니다.")
        cred_dir = os.environ.get("CREDENTIALS_DIRECTORY", "")
        if not cred_dir:
            raise RuntimeError("CREDENTIALS_DIRECTORY 환경변수가 설정되지 않았습니다.")
        base = Path(cred_dir)
        if not base.is_absolute() or base.is_symlink() or not base.is_dir():
            raise RuntimeError("CREDENTIALS_DIRECTORY가 유효한 디렉터리가 아닙니다.")
        path = base / pw_cred
    else:
        path = Path(pw_file)
        if not path.is_absolute():
            raise RuntimeError("--db-password-file은 절대 경로여야 합니다.")
    if path.is_symlink() or not path.is_file():
        raise RuntimeError("DB 비밀번호 자격증명 파일이 없거나 심볼릭 링크입니다.")
    if os.name != "nt":
        mode = path.stat().st_mode
        if mode & 0o027:
            raise RuntimeError("DB 비밀번호 자격증명 파일 권한이 너무 넓습니다(그룹 쓰기/기타 접근 금지).")
    return path


def read_password_bytes(path):
    if path.is_symlink() or not path.is_file():
        raise RuntimeError("DB 비밀번호 자격증명 파일이 없거나 심볼릭 링크입니다.")
    if os.name != "nt":
        mode = path.stat().st_mode
        if mode & 0o027:
            raise RuntimeError("DB 비밀번호 자격증명 파일 권한이 너무 넓습니다.")
    raw = path.read_bytes()
    if len(raw) > 4096:
        raise RuntimeError("DB 비밀번호 자격증명 파일 크기가 비정상입니다.")
    if raw.endswith(b"\r\n"):
        raw = raw[:-2]
    elif raw.endswith(b"\n"):
        raw = raw[:-1]
    if not raw or len(raw) > 512 or b"\n" in raw or b"\r" in raw or b"\x00" in raw:
        raise RuntimeError("DB 비밀번호 자격증명 형식이 잘못되었습니다.")
    return bytearray(raw)


def run(args):
    # fork한 독립 감독 프로세스가 같은 open-file-description을 유지한다. LOCK_UN을 호출하지 않는다.
    import fcntl
    resolve_password_path(args)
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", args.helper_image):
        raise RuntimeError("helper 이미지의 검증된 sha256 ID가 필요합니다.")
    source, state, backups, root = (Path(v).resolve() for v in
                                   (args.source_dir, args.state_dir, args.backup_dir, args.root))
    if not all(p.is_dir() for p in (source, state, backups, root)):
        raise RuntimeError("기존 source/state/backup/root 디렉터리가 필요합니다.")
    image = json.loads(checked(["docker", "image", "inspect", "--format",
                                '{"Architecture":{{json .Architecture}},"Os":{{json .Os}}}', args.helper_image]))
    if image["Architecture"] != "arm64" or image["Os"] != "linux":
        raise RuntimeError("검증된 Linux ARM64 helper가 아닙니다.")
    locks = [root / ".oracle-deploy/lock", Path(args.backup_lock)]
    if not locks[1].is_absolute() or locks[0].resolve() == locks[1].resolve():
        raise RuntimeError("배포와 백업의 서로 다른 기존 공용 잠금 파일이 필요합니다.")
    with ExitStack() as stack:
        for path in locks:
            if not path.is_file() or path.is_symlink():
                raise RuntimeError("기존 공용 잠금 파일이 없거나 심볼릭 링크입니다.")
            stream = stack.enter_context(path.open("r"))
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        proof = maintenance_proof(args)
        return run_supervised(args, source, state, backups, proof)


def helper_command(args, source, state, backups, temporary, name, operation):
    non_interactive = bool(getattr(args, "non_interactive", False))
    command = ["docker", "create", "--name", name, "--label", "calfit.demo.reset.operation=" + operation,
               "-i" if non_interactive else "-it", "--pull=never", "--platform", "linux/arm64",
               "--network", "container:" + args.mysql_container, "--user", f"{os.getuid()}:{os.getgid()}",
               "--read-only", "--tmpfs", "/tmp:rw,nosuid,nodev,size=64m", "--cap-drop", "ALL",
               "--security-opt", "no-new-privileges", "--pids-limit", "128"]
    for host, guest, readonly in [(source, "/demo", True), (state, "/state", False),
                                 (backups, "/backup", True), (Path(temporary), "/guard", True)]:
        command += ["--mount", f"type=bind,source={host},target={guest}" + (",readonly" if readonly else "")]
    env_vars = dict(DEMO_DB_HOST="127.0.0.1", DEMO_DB_PORT="3306", DEMO_DB_USER=args.db_user,
                    DEMO_DB_NAME=args.expected_db_name, PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1")
    if non_interactive:
        env_vars["DEMO_DB_PASSWORD_STDIN"] = "1"
    for key, value in env_vars.items():
        command += ["-e", key + "=" + value]
    command += [args.helper_image, "python", "/demo/demo.py", "reset", "--state-dir", "/state",
                "--expected-server-uuid", args.expected_server_uuid, "--expected-db-name", args.expected_db_name,
                "--maintenance-file", "/guard/maintenance.json", "--backup-receipt", "/backup/" + args.backup_receipt]
    for opt in ("as_of", "confirm_workspace", "approve_reset"):
        if getattr(args, opt):
            command += ["--" + opt.replace("_", "-"), getattr(args, opt)]
    command += ["--apply" if args.apply else "--dry-run"]
    if args.recover:
        command.append("--recover")
    return command


def container_state(name, operation):
    # daemon 응답 실패와 컨테이너 부재를 구분한다. Env/health 로그는 읽지 않는다.
    ids = checked(["docker", "ps", "-aq", "--filter", "name=^/" + name + "$"]).split()
    if not ids:
        return None
    template = ('{"running":{{json .State.Running}},"status":{{json .State.Status}},'
                '"exit":{{json .State.ExitCode}},'
                '"operation":{{json (index .Config.Labels "calfit.demo.reset.operation")}}}')
    value = json.loads(checked(["docker", "inspect", "--format", template, name]))
    if value["operation"] != operation:
        raise RuntimeError("감독 대상 컨테이너 소유권이 다릅니다.")
    return value


def wait_stopped(name, operation):
    # CLI의 종료는 컨테이너의 종료가 아니다. 확인 불능이면 잠금을 가진 채 대기한다.
    stopped = None
    while True:
        try:
            value = container_state(name, operation)
            if value is None:
                return stopped
            if not value["running"] and value["status"] in {"created", "exited", "dead"}:
                stopped = value
                # start RPC가 아직 진행 중일 수 있다. 제거 및 부재 확인 전에는 반환하지 않는다.
                checked(["docker", "rm", "--force", name])
            else:
                checked(["docker", "stop", "--time", "30", name])
        except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError):
            # 닫힌 SSH/pipe의 진단 출력 실패도 잠금 해제 사유가 되어서는 안 된다.
            try:
                print("감독: Helper 종료 미확인. 공용 잠금을 유지합니다.", file=sys.stderr, flush=True)
            except (OSError, ValueError):
                pass
        time.sleep(1)


def supervise(args, source, state, backups, proof, operation):
    name = "calfit-demo-reset-" + operation
    # guard가 죽어도 증거 mount/감독 정보가 남는다. 감독자만 종료 확인 후 정리한다.
    with tempfile.TemporaryDirectory(prefix=".reset-operator-", dir=state) as temporary:
        metadata = dict(supervisor_pid=os.getpid(), container=name, operation=operation)
        (Path(temporary) / "supervisor.json").write_text(json.dumps(metadata), encoding="utf-8")
        print("reset 감독: " + json.dumps(metadata), file=sys.stderr, flush=True)
        code = 1
        try:
            fresh = maintenance_proof(args)
            if fresh["backend"] != proof["backend"] or fresh["started_at"] != proof["started_at"]:
                raise RuntimeError("점검 이후 BE 실행 이력이 변경됐습니다.")
            proof_path = Path(temporary) / "maintenance.json"
            proof_path.write_text(json.dumps(fresh), encoding="utf-8")
            os.chmod(proof_path, 0o600)
            checked(helper_command(args, source, state, backups, temporary, name, operation))
            if bool(getattr(args, "non_interactive", False)):
                secret_buf = None
                payload = None
                try:
                    secret_path = resolve_password_path(args)
                    secret_buf = read_password_bytes(secret_path)
                    payload = bytes(secret_buf) + b"\n"
                    code = subprocess.run(
                        ["docker", "start", "--attach", "--interactive", name],
                        input=payload,
                        check=False,
                    ).returncode
                finally:
                    if secret_buf is not None:
                        for idx in range(len(secret_buf)):
                            secret_buf[idx] = 0
                    payload = None
            else:
                code = subprocess.run(["docker", "start", "--attach", "--interactive", name], check=False).returncode
        except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError):
            print("감독: Helper 실행 오류. 실제 종료를 확인합니다.", file=sys.stderr, flush=True)
        finally:
            value = wait_stopped(name, operation)
        if value is not None:
            code = code or value["exit"] or (1 if value["status"] == "created" else 0)
        return code


def run_supervised(args, source, state, backups, proof):
    sys.stdout.flush()
    sys.stderr.flush()
    operation = secrets.token_hex(16)
    pid = os.fork()
    if pid == 0:
        os.setsid()
        for sig in (signal.SIGHUP, signal.SIGINT, signal.SIGTERM):
            signal.signal(sig, signal.SIG_IGN)
        code = supervise(args, source, state, backups, proof, operation)
        for stream in (sys.stdout, sys.stderr):
            try:
                stream.flush()
            except (OSError, ValueError):
                pass
        os._exit(code if 0 <= code <= 255 else 1)
    # 부모의 종료/close는 자식이 공유한 open-file-description의 flock를 해제하지 않는다.
    _, status = os.waitpid(pid, 0)
    # 감독자 자체의 예외/강제 종료에도 살아 있는 부모가 같은 잠금을 놓기 전에 인계받는다.
    wait_stopped("calfit-demo-reset-" + operation, operation)
    code = os.waitstatus_to_exitcode(status)
    return code if code >= 0 else 1


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    for name in ("root", "source-dir", "state-dir", "backup-dir", "backup-lock", "backup-timer", "backup-service",
                 "backup-receipt", "mysql-container", "helper-image", "db-user", "expected-server-uuid", "expected-db-name"):
        result.add_argument("--" + name, required=True)
    mode = result.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true")
    mode.add_argument("--dry-run", action="store_true")
    for name in ("as-of", "confirm-workspace", "approve-reset"):
        result.add_argument("--" + name)
    result.add_argument("--recover", action="store_true")
    result.add_argument("--non-interactive", action="store_true",
                        help="TTY 없이 systemd 등에서 비대화형으로 실행 (-i stdin 자격증명 전달)")
    secret_group = result.add_mutually_exclusive_group()
    secret_group.add_argument("--db-password-file", help="비대화형 DB 비밀번호 파일 절대 경로")
    secret_group.add_argument("--db-password-credential", help="CREDENTIALS_DIRECTORY 안의 systemd 자격증명 이름")
    return result


if __name__ == "__main__":
    arguments = parser().parse_args()
    try:
        if not re.fullmatch(r"[A-Za-z0-9_.-]+\.json", arguments.backup_receipt):
            raise RuntimeError("backup-receipt는 backup-dir 안의 JSON 파일명이어야 합니다.")
        raise SystemExit(run(arguments))
    except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError):
        # Docker inspect/명령 예외 원문에는 환경변수가 포함될 수 있다.
        print("중단: 점검 조건/공용 잠금/대상/증거를 확인하세요. 서비스는 변경하지 않았습니다.", file=__import__("sys").stderr)
        raise SystemExit(1)
