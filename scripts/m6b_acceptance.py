"""M6b 的唯一入口是 restore-drill.sh --m6b，不接收现有服务、账户或数据目录。"""
import json
import os
import re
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

    # 仅用本轮私有临时目录和本地滤镜；不读用户媒体。
    generate = ['ffmpeg', '-nostdin', '-n', '-loglevel', 'error', '-f', 'lavfi', '-i']
    run = drill.resources
    # 原图必须大于灯箱的 512px 海报，避免把缩略图当成原件。
    run.command(generate + ['testsrc2=size=960x540', '-frames:v', '1', str(run.root / 'sample.jpg')],
                stderr=subprocess.PIPE)
    run.command(generate + ['testsrc2=size=320x180:rate=24', '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=48000',
        '-t', '16', '-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-threads', '2', '-c:a', 'aac',
        '-movflags', '+faststart', str(run.root / 'sample.mp4')], stderr=subprocess.PIPE)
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
    output, _ = child.communicate(timeout=420)
    lines = output.decode('utf8').splitlines()
    if lines[:1] == ['RETRY']:
        print('首次 Chrome 初始化超时，已清理，重试一次')
        lines.pop(0)
    if child.returncode or len(lines) != 3 or lines[-1] != 'PASS':
        stage = lines[-1] if lines else ''
        if stage not in ('私有管道', '监听身份', '启动', '成员登录', '导航', '新建目录', '文件上传', '最近修改',
                         '过滤和双视图', '退出并切换管理员', '分片中断', '续传', '版本', '回滚', '回收', '恢复',
                         '授权', '共享入口', '撤权', '样本上传', '媒体索引', '封面', '首页冷启', '照片冷启',
                         '时间线请求', '目录请求', '原件请求', '首页缩略图', '照片缩略图', '首屏白名单',
                         '分页', '灯箱', '日期相册', '建库', '扫描', '影音', '解码', '进度写入', '续播',
                         '设备', '会话', '存储试算', '任务定位', '审计', '请求检查'):
            stage = '浏览器场景'
        print('FAIL M6b ' + stage)
        safe(child.returncode != 2)
        return 1
    verify(drill, api)
    for label, line in zip(('首页', '照片'), lines):
        safe(re.fullmatch(r'[1-9][0-9]{0,3} [1-9][0-9]{0,8} [1-9][0-9]{0,3} [1-9][0-9]{0,8} [1-9][0-9]?', line))
        static_count, static_bytes, api_count, api_bytes, thumbs = line.split()
        print(f'{label} 5Mbps dist {static_count} 次 {static_bytes} B；回环 API {api_count} 次 {api_bytes} B（含缩略图 {thumbs} 次）')
    print('PASS M6b 成员与管理员、导航、目录、上传与续传、最近修改、过滤、双视图、版本回滚、恢复、共享撤权')
    print('PASS M6b 照片分页与当前原件（200、逐字节一致、960×540）、日期相册、影音直放解码与续播、设备、会话、存储试算、任务定位、审计')
    return 0
