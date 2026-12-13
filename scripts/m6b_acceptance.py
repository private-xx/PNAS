"""M6b 的唯一入口是 restore-drill.sh --m6b，不接收现有服务、账户或数据目录。"""
import json
import os
from pathlib import Path
import subprocess

from m6a_isolation import safe

ROOT = Path(__file__).resolve().parents[1]


def check_environment():
    # 在 M6a 清空环境之前拒绝额外的前端/浏览器覆盖。截图只准输出到任务目录。
    safe(not any(k.upper().startswith(('M6B_', 'LIVE_', 'VITE_', 'PLAYWRIGHT_', 'PW_', 'NODE_OPTIONS',
                                      'API_URL', 'API_ORIGIN', 'FRONTEND_', 'E2E_', 'BROWSER_', 'QA_'))
                 for k in os.environ if k != 'QA_SHOTS'))
    shots = os.environ.get('QA_SHOTS')
    if shots:
        directory = ROOT / '.superpowers/sdd/2026-12-13-m6b-apple-ui'
        safe(directory.is_dir() and directory == directory.resolve() == Path(os.path.abspath(shots)))
        return str(directory)


def verify(drill, api):
    run = drill.resources
    run.verify()
    run.verify_source(drill.work / 'src-data')
    safe(api.process is drill.processes['src'] and api.process in run.children
         and api.base == f'http://127.0.0.1:{drill.src_port}'
         and api.request('GET', '/actuator/health')[0] == 200)


def acceptance(new_drill):
    drill = new_drill()
    drill.prepare()
    safe(drill.src_port not in (5432, 8080, 18080, drill.db_port) and drill.db_port != 18080)
    api = drill.source()
    verify(drill, api)
    api.login('admin', drill.admin_password)
    member = api.json('POST', '/users', dict(username='live-member', displayName='临时成员',
                                             password=drill.member_password))
    if member.get('role') != 'MEMBER':
        return 1
    verify(drill, api)

    # 不传 URL、端口或数据库环境。只继承匿名管道的读端，禁用标准输入。
    env = {key: os.environ[key] for key in ('PATH', 'HOME', 'TMPDIR', 'LANG', 'QA_SHOTS') if key in os.environ}
    reader, writer = os.pipe()
    with os.fdopen(reader, 'rb') as pipe, os.fdopen(writer, 'w') as stream:
        json.dump(dict(pid=api.process.pid, tag=api.tag, admin=drill.admin_password,
                       member=drill.member_password), stream)
        stream.close()
        child = drill.resources.spawn(['node', 'qa/live.mjs'], cwd=ROOT / 'frontend',
            env=dict(env, M6B_FD=str(reader)), pass_fds=(reader,), stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    output, _ = child.communicate(timeout=180)
    if child.returncode or output != b'PASS\n':
        stage = output.decode('utf8', errors='ignore').strip()
        if stage not in ('私有管道', '监听身份', '启动', '成员登录', '导航', '新建目录', '文件上传', '最近修改', '过滤和双视图', '退出并切换管理员'):
            stage = '浏览器场景'
        print('FAIL M6b ' + stage)
        safe(child.returncode != 2)
        return 1
    verify(drill, api)
    print('PASS M6b 成员与管理员登录、导航、空首页、目录、上传、最近修改、名称过滤及双视图')
    return 0
