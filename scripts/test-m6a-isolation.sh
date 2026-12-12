#!/usr/bin/env bash
# 默认仅跑否定用例，不需要 Docker；--package 另跑回环隔离下的两个全量包。
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != --package ]; }; then exit 2; fi
umask 077
work=$(mktemp -d /tmp/pnas-negative.XXXXXXXX)
work=$(cd "$work" && pwd -P)
run_id=$(python3 -I -c 'import secrets; print(secrets.token_hex(16))')
echo "$run_id" >"$work/.run"
trap 'test ! -L "$work" && test "$(cat "$work/.run")" = "$run_id" && rm -rf -- "$work"' EXIT
sentinel=$work/sentinel
: >"$sentinel"
for tool in docker curl mvn java rm; do
  printf '#!/bin/sh\necho unexpected >>"%s/actions"\nexit 90\n' "$work" >"$work/$tool"
  chmod 700 "$work/$tool"
done
rejectExternalTargets() {
  local rc=0
  env PATH="$work:$PATH" "$@" >"$work/result" 2>&1 || rc=$?
  test "$rc" -eq 2 && test ! -e "$work/actions" && test -f "$sentinel" || {
    echo "FAIL rejectExternalTargets: rc=$rc"; exit 1;
  }
}
entry=scripts/acceptance-m6a.sh
test -f "$entry" || { echo 'FAIL rejectExternalTargets: 缺少隔离入口'; exit 1; }
for key in BASE BASE_URL DB_URL DATABASE_URL DB_CONTAINER PGHOST PGPASSWORD PGDATABASE PNAS_DB_USER PNAS_DATA_DIR DATA_DIR BACKUP_DIR SPRING_DATASOURCE_URL PNAS_DRILL_DB_CONTAINER PNAS_DRILL_REPORT_PATH PNAS_RUN_ID SERVER_PORT; do
  rejectExternalTargets "$key=$sentinel" bash "$entry" --regression
done
rejectExternalTargets bash "$entry" http://invalid.invalid
rejectExternalTargets bash "$entry" --regression --data-dir "$work"
rejectExternalTargets PNAS_DRILL_DB_CONTAINER=unmarked bash scripts/restore-drill.sh
echo 'PASS rejectExternalTargets'
abortCleansOnlyOwnResources() {
  python3 -IB - "$sentinel" <<'PY'
from pathlib import Path
import json, os, signal, sys
from unittest.mock import patch
sys.path.insert(0, 'scripts')
from m6a_isolation import IMAGE, LABEL, Run, Unsafe, interrupt
sentinel = Path(sys.argv[1])
# 缺少本轮根标记时，连探测容器都不能做，也不递归删除目录。
run = Run()
run.marker.unlink()
with patch('subprocess.run', side_effect=AssertionError('不应访问 Docker')):
    try:
        run.close()
    except Unsafe as exc:
        assert exc.code == 2 and run.root.is_dir()
    else:
        raise AssertionError('未拒绝无标记目录')
run.root.rmdir()
# 模拟标记丢失/容器 ID 被替换，只有本轮 ID 的只读 inspect 可以发生。
with Run() as run:
    cid = 'a' * 64
    for identity, labels in [(cid, {}), (cid, None), ('b' * 64, {LABEL: run.token})]:
        obj = {'Id': identity, 'Config': {'Labels': labels, 'Image': IMAGE}, 'Name': '/pnas-' + run.token}
        with patch.object(run, 'docker', return_value=json.dumps([obj])) as docker:
            run.cid = cid
            try:
                run.close()
            except Unsafe as exc:
                assert exc.code == 2 and run.root.exists()
            else:
                raise AssertionError('错误清理未确权容器')
            finally:
                run.cid = None
            docker.assert_called_once_with('container', 'inspect', cid)
    source = run.root / 'src-data'
    run.new_source(source)
    source.rename(run.root / 'original')
    source.mkdir()
    try:
        run.binding(source)
    except Unsafe as exc:
        assert exc.code == 2 and not list(source.iterdir())
    else:
        raise AssertionError('未拒绝替换源目录')
signal.signal(signal.SIGTERM, interrupt)
try:
    with Run() as run:
        process = run.spawn([sys.executable, '-I', '-c', 'import signal; signal.pause()'])
        os.kill(os.getpid(), signal.SIGTERM)
except InterruptedError:
    pass
assert process.poll() is not None and not run.root.exists() and sentinel.is_file()
PY
  test -f "$sentinel"
  echo 'PASS abortCleansOnlyOwnResources'
}
abortCleansOnlyOwnResources
# 不得把未执行或只有退出码 0 且无统计的阶段报成通过。
python3 -IB - <<'PY'
import sys
sys.path.insert(0, 'scripts')
from m6a_acceptance import summary
assert summary(0, '== 结果: PASS=4 FAIL=0 ==') == (4, 0)
assert summary(0, '无结果')[1] and summary(1, 'PASS=2 FAIL=0')[1]
assert summary(0, 'PASS=0 FAIL=0')[1] and summary(0, 'PASS=1 FAIL=1')[1]
print('PASS requireStageSummary')
PY

[ "$#" -eq 1 ] || exit 0
# Testcontainers 默认还会启动 Ryuk 并把数据库发布到全部接口。只在本轮
# Surefire 子 JVM 加载 SPI，不改项目测试、POM 或用户目录的持久配置。
python3 -IB -c 'import sys; sys.path.insert(0,"scripts"); from m6a_isolation import clean_environment; clean_environment()'
docker --host unix:///var/run/docker.sock image inspect postgres:16-alpine >/dev/null
mkdir -p "$work/META-INF/services"
cat >"$work/Loopback.java" <<'JAVA'
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.*;
import java.util.*;
public class Loopback implements org.testcontainers.core.CreateContainerCmdModifier {
    public CreateContainerCmd modify(CreateContainerCmd cmd) {
        if (!"postgres:16-alpine".equals(cmd.getImage())) throw new IllegalStateException("镜像错误");
        var labels = new HashMap<>(cmd.getLabels());
        labels.put("pnas.m6a.run", System.getenv("T9_RUN"));
        cmd.withLabels(labels).withName("pnas-test-" + UUID.randomUUID());
        cmd.getHostConfig().withPublishAllPorts(false).withPortBindings(
            new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5432)));
        System.out.println("T9 限定新建带标记 postgres:16-alpine 127.0.0.1");
        return cmd;
    }
}
JAVA
echo Loopback >"$work/META-INF/services/org.testcontainers.core.CreateContainerCmdModifier"
repo=$PWD/.tools/m2repo
javac -cp "$repo/org/testcontainers/testcontainers/1.20.4/testcontainers-1.20.4.jar:$repo/com/github/docker-java/docker-java-api/3.4.0/docker-java-api-3.4.0.jar" "$work/Loopback.java"
package() {
  env -i PATH="$PATH" JAVA_HOME="${JAVA_HOME:?需要 JDK 21}" HOME="$work" TMPDIR="$work" LANG=en_US.UTF-8 \
    TESTCONTAINERS_RYUK_DISABLED=true TESTCONTAINERS_CHECKS_DISABLE=true TESTCONTAINERS_REUSE_ENABLE=false \
    T9_RUN="$run_id" SERVER_ADDRESS=127.0.0.1 TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1 DOCKER_HOST=unix:///var/run/docker.sock \
    mvn -B -o -s ../.tools/maven-settings.xml -Dmaven.test.additionalClasspath="$work" \
    "-DargLine=-Duser.home=$work -Duser.dir=$work -Djava.io.tmpdir=$work" "$@" package 2>&1 |
    grep -E '^(T9 限定新建|\[(INFO|ERROR)\] (Tests run: [0-9]+, Failures:|BUILD (SUCCESS|FAILURE)$))'
}
status=0
(cd backend && package -Dpnas.stream.ffmpeg-bin="$(command -v ffmpeg)") || status=$?
(cd agent && package) || status=$?
left=$(docker --host unix:///var/run/docker.sock container ls -aq --filter "label=pnas.m6a.run=$run_id")
test -z "$left" || { echo 'FAIL 本轮测试容器未清理'; exit 1; }
echo 'PASS 本轮 Testcontainers 无残留'
exit "$status"
