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
for key in BASE BASE_URL AGENT_JAR DB_URL DATABASE_URL DB_CONTAINER PGHOST PGPASSWORD PGDATABASE PNAS_DB_USER PNAS_DATA_DIR DATA_DIR BACKUP_DIR SPRING_DATASOURCE_URL PNAS_DRILL_DB_CONTAINER PNAS_DRILL_REPORT_PATH PNAS_RUN_ID SERVER_PORT; do
  rejectExternalTargets "$key=$sentinel" bash "$entry" --regression
done
rejectExternalTargets bash "$entry" http://invalid.invalid
rejectExternalTargets bash "$entry" --regression --data-dir "$work"
rejectExternalTargets PNAS_DRILL_DB_CONTAINER=unmarked bash scripts/restore-drill.sh
live=scripts/restore-drill.sh
rejectExternalTargets bash "$live" --m6b http://invalid.invalid
rejectExternalTargets bash "$live" --m6b --regression
rejectExternalTargets bash "$live" --m6b --m6b
for key in BASE BASE_URL DB_URL DOCKER_HOST PNAS_DRILL_SRC_PORT PNAS_DRILL_DB_CONTAINER SERVER_PORT \
           M6B_URL M6B_PORT M6B_FD QA_BASE_URL QA_SHOTS VITE_API_URL PLAYWRIGHT_WS_ENDPOINT NODE_OPTIONS; do
  rejectExternalTargets "$key=$sentinel" bash "$live" --m6b
done
rejectExternalTargets node frontend/qa/live.mjs http://invalid.invalid
rejectExternalTargets node frontend/qa/live.mjs <<<'{"port":18080}'
rejectExternalTargets M6B_FD=3 node frontend/qa/live.mjs 3<"$sentinel"
echo 'PASS rejectExternalTargets'
# 假 Docker 只记动作，不输出环境和参数。单独的 --m6b 必须走到新建且不可回退。
cat >"$work/docker" <<'SH'
#!/bin/bash
action=unexpected
if [[ $1 == create && $2 == --pull=never && $3 == --name && $4 =~ ^pnas-[0-9a-f]{32}$ &&
      $5 == --label && $6 == "pnas.m6a.run=${4#pnas-}" && $7 == -p && $8 == 127.0.0.1::5432 &&
      ${!#} == postgres:16-alpine ]]; then action=create; fi
echo "$action" >>"${0%/*}/actions"
exit 90
SH
rc=0
PATH="$work:$PATH" bash "$live" --m6b >"$work/result" 2>&1 || rc=$?
test "$rc" -eq 1 && test "$(cat "$work/actions")" = create && test -f "$sentinel" || {
  echo "FAIL m6bCreatesIsolatedRun: rc=$rc"; exit 1;
}
echo 'PASS m6bCreatesIsolatedRun'

# 已确认隔离身份后的业务异常应返回 1，且不能继续启动浏览器。
python3 -IB - <<'PY'
import sys
from unittest.mock import Mock, patch
sys.path.insert(0, 'scripts')
import m6b_acceptance as m6b
drill = Mock(src_port=32001, db_port=32002)
drill.source.return_value.json.return_value = {'role': 'ADMIN'}
with patch.object(m6b, 'verify'):
    assert m6b.acceptance(lambda: drill) == 1
drill.resources.spawn.assert_not_called()
PY
echo 'PASS m6bRejectsUnexpectedRoleAsScenarioFailure'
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
saved = run.marker.rename(run.root / 'saved')
with patch('subprocess.run', side_effect=AssertionError('不应访问 Docker')):
    try:
        run.close()
    except Unsafe as exc:
        assert exc.code == 2 and run.root.is_dir()
    else:
        raise AssertionError('未拒绝无标记目录')
saved.rename(run.marker)
run.close()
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
    finally:
        source.rmdir()
        (run.root / 'original').rename(source)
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
python3 -IB - <<'PY'
import os, select, subprocess, sys, unittest
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0, 'scripts')
from m6a_isolation import Run, Unsafe


class Cleanup(unittest.TestCase):
    def setUp(self):
        self.run_dir = run = Run()
        self.addCleanup(lambda: run.close() if run.root.exists() else None)
        self.source = run.root / 'src-data'
        run.new_source(self.source)

    def refused(self, sentinel):
        with self.assertRaises(Unsafe) as error:
            self.run_dir.close()
        self.assertEqual(error.exception.code, 2)
        self.assertEqual(sentinel.read_bytes(), b'keep')

    def test_replaced_source_preserves_sentinel(self):
        original = self.source.rename(self.run_dir.root / 'original')
        self.source.mkdir()
        sentinel = self.source / 'sentinel'
        sentinel.write_bytes(b'keep')
        try:
            self.refused(sentinel)
        finally:
            if original.exists():
                sentinel.unlink()
                self.source.rmdir()
                original.rename(self.source)

    def test_missing_source(self):
        original = self.source.rename(self.run_dir.root / 'original')
        sentinel = original / 'sentinel'
        sentinel.write_bytes(b'keep')
        try:
            self.refused(sentinel)
        finally:
            if original.exists():
                original.rename(self.source)

    def test_lost_binding(self):
        self.run_dir.binding(self.source)
        marker, = self.source.glob('.pnas-source-*')
        saved = marker.rename(self.source / 'saved')
        sentinel = self.source / 'sentinel'
        sentinel.write_bytes(b'keep')
        try:
            self.refused(sentinel)
        finally:
            if saved.exists():
                saved.rename(marker)

    def test_replaced_binding_directory(self):
        self.run_dir.binding(self.source)
        thumbs = self.source / 'derived' / 'thumbs'
        saved = thumbs.rename(self.source / 'saved')
        thumbs.mkdir()
        sentinel = thumbs / 'sentinel'
        sentinel.write_bytes(b'keep')
        try:
            self.refused(sentinel)
        finally:
            if saved.exists():
                sentinel.unlink()
                thumbs.rmdir()
                saved.rename(thumbs)

    def test_copied_root_marker(self):
        marker = self.run_dir.marker
        saved = marker.rename(self.run_dir.root / 'saved')
        marker.write_bytes(saved.read_bytes())
        sentinel = self.source / 'sentinel'
        sentinel.write_bytes(b'keep')
        try:
            self.refused(sentinel)
        finally:
            if saved.exists():
                saved.replace(marker)

    def test_nested_mount(self):
        deep = self.run_dir.root / 'other' / 'deep'
        deep.mkdir(parents=True)
        sentinel = deep / 'sentinel'
        sentinel.write_bytes(b'keep')
        is_mount = Path.is_mount
        with patch.object(Path, 'is_mount', lambda p: p == deep or is_mount(p)):
            self.refused(sentinel)

    def test_unverifiable_tree(self):
        sentinel = self.source / 'sentinel'
        sentinel.write_bytes(b'keep')
        with patch.object(Path, 'is_mount', side_effect=OSError):
            self.refused(sentinel)

    def test_lost_process_identity(self):
        child = self.run_dir.spawn([sys.executable, '-I', '-c', 'import signal; signal.pause()'])
        for invalid in (patch('os.waitid', side_effect=ChildProcessError), patch('os.getpgid', return_value=0)):
            with invalid, patch('os.killpg', side_effect=AssertionError) as send:
                with self.assertRaises(Unsafe):
                    self.run_dir.stop(child)
                send.assert_not_called()

    def test_group_disappearance_after_reap(self):
        child = self.run_dir.spawn([sys.executable, '-I', '-c', 'pass'])
        killpg = os.killpg
        probes = []

        def delayed(pgid, sig):
            if sig == 0:
                probes.append(pgid)
                if len(probes) == 1:
                    raise PermissionError
            return killpg(pgid, sig)

        with patch('os.killpg', delayed):
            self.run_dir.stop(child)
        self.assertGreaterEqual(len(probes), 2)

    def test_group_timeout_does_not_block_other_groups(self):
        import time
        run = self.run_dir
        sentinel = self.source / 'sentinel'
        sentinel.write_bytes(b'keep')
        other = run.spawn([sys.executable, '-I', '-c', 'import time; time.sleep(15)'])
        late = run.spawn([sys.executable, '-I', '-c', 'pass'])  # 逆序清理，先遇到超时组
        killpg = os.killpg
        probes = []

        def timeout(pgid, sig):
            self.assertIn(pgid, (late.pgid, other.pgid))
            child = late if pgid == late.pgid else other
            if child.returncode is not None:
                self.assertEqual(sig, 0, '不得向已回收的组补发终止信号')
                if child is late and len(probes) < 2:
                    probes.append(sig)
                    return  # 模拟组仍存在，每次探测令模拟时钟推进 6 秒
            return killpg(pgid, sig)

        try:
            with patch.object(run, 'cid', 'a' * 64), patch.object(run, 'docker', side_effect=AssertionError) as docker, \
                    patch('os.killpg', timeout), patch('m6a_isolation.time', wraps=time) as clock:
                clock.monotonic.side_effect = lambda: time.monotonic() + 6 * len(probes)
                for attempt in (1, 2):
                    self.refused(sentinel)
                    docker.assert_not_called()
                    self.assertIsNotNone(late.returncode)
                    self.assertFalse(late.stopped)
                    with self.subTest(attempt=attempt):
                        self.assertEqual(probes, [0] * attempt)
                        self.assertTrue(other.stopped, '其余登记组未退场')
                run.stop(late)  # 第三次仍拦截非零信号，但允许真实探测确认消失
                self.assertTrue(late.stopped)
        finally:
            # 即使旧实现重试失败，也只用真实的 0 探测确认消失；再由 setUp 的
            # 清理回调停止其余组、核验并回收根。模拟容器和时钟此时均已撤销。
            if late.returncode is not None and not late.stopped:
                with self.assertRaises(ProcessLookupError):
                    killpg(late.pgid, 0)
                late.stopped = True

    def descendants(self, early):
        # 仅后代写就绪字节；控制端关闭或超时也会自行退出，红灯不遗留进程。
        program = '''
import os, select, signal, sys
if os.fork() == 0:
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    os.write(1, b'!')
    select.select([0], [], [], 30)
elif sys.argv[1] == 'wait':
    signal.pause()
'''
        child = self.run_dir.spawn([sys.executable, '-I', '-c', program, 'exit' if early else 'wait'],
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        with child.stdin, child.stdout:
            self.assertTrue(select.select([child.stdout], [], [], 5)[0])
            self.assertEqual(child.stdout.read(1), b'!')
            if early:
                self.assertEqual(child.wait(timeout=5), 0)
            try:
                self.run_dir.stop(child)
                self.assertTrue(select.select([child.stdout], [], [], 1)[0], '拒绝 TERM 的后代仍存活')
                self.assertEqual(child.stdout.read(), b'')
                with patch('os.killpg', side_effect=AssertionError('重复向已回收的组发信号')):
                    self.run_dir.stop(child)
            finally:
                child.stdin.close()
                self.assertTrue(select.select([child.stdout], [], [], 5)[0])

    def test_leader_already_exited(self):
        self.descendants(True)

    def test_leader_exits_on_term(self):
        self.descendants(False)


unittest.main(verbosity=2)
PY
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

python3 -IB - "$work" <<'PY'
# 模拟旧版、无版本号和本轮 Maven 产物同时存在；不调用真实构建或旧验收脚本。
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import Mock, patch
import sys
sys.path.insert(0, 'scripts')
import m6a_acceptance as acceptance
root = Path(sys.argv[1])
target = root / 'agent/target'
target.mkdir(parents=True)
(target.parent / 'pom.xml').write_text('<project><version>9.1-SNAPSHOT</version></project>')
(target / 'pnas-agent.jar').write_bytes(b'stale')
(target / 'pnas-agent-0.0.1.jar').write_bytes(b'stale')
drill = Mock(work=root, java=Path('/jdk/bin/java'))
drill.package.side_effect = lambda *_: (target / 'pnas-agent-9.1-SNAPSHOT.jar').write_bytes(b'current')
drill.source.return_value.request.return_value = (200,)
proc = drill.resources.spawn.return_value
proc.returncode, proc.communicate.return_value = 0, ('PASS=1 FAIL=0', None)
with patch.object(acceptance, 'SCRIPTS', root / 'scripts'), redirect_stdout(StringIO()):
    assert acceptance.regression(drill)
jar, = [c.kwargs['env'].get('AGENT_JAR') for c in drill.resources.spawn.call_args_list
        if Path(c.args[0][1]).name == 'acceptance-m4.sh']
assert jar and Path(jar).read_bytes() == b'current', 'M4 未明确使用本轮 Agent JAR'
print('PASS useCurrentAgentJar')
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
