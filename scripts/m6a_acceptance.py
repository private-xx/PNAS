"""真实 HTTP 场景；只接收同进程创建的隔离演练实例。"""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import time
from urllib.parse import urlencode
from uuid import UUID
from xml.etree import ElementTree

from m6a_isolation import safe

SCRIPTS = Path(__file__).resolve().parent
POLICY = '/admin/storage/policy'
MAINTENANCE = '/admin/storage/maintenance'
DEFAULTS = dict(retentionDays=30, trashEnabled=False, gcEnabled=False)


def summary(rc, output):
    match = re.search(r'PASS=(\d+) FAIL=(\d+)(?: ==)?\s*$', output)
    if not match:
        return 0, 1
    passed, failed = map(int, match.groups())
    return passed, failed or int(bool(rc) or not passed)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def download(client, path):
    response = client.request('GET', '/api/v1' + path)
    return digest(client.expect(response, 200, '下载')[1])


def trash(client, node):
    client.expect(client.request('DELETE', '/api/v1/nodes/' + node), 204, '移入回收站')
    return next(n['trashedAt'] for n in client.json('GET', '/nodes?trash=true') if n['id'] == node)


def enqueue(admin, path):
    # 只在同类任务正在执行时等它结束，然后另行提交，不能复用旧成功结果。
    deadline = time.monotonic() + 90
    while True:
        response = admin.request('POST', '/api/v1' + path)
        if response[0] != 409 or time.monotonic() >= deadline:
            return admin.wait_job(json.loads(admin.expect(response, 202, '提交任务')[1])['jobId'])
        time.sleep(0.5)


def sharing(d, admin):
    def member(name):
        password = secrets.token_hex(16)
        user = admin.json('POST', '/users', dict(username=name, displayName=name, password=password))
        d.check(user['role'] == 'MEMBER', '创建普通成员')
        client = type(admin)(d.src_port, admin.process, admin.tag)
        client.login(name, password)
        return client, str(UUID(user['id']))

    owner, a = member('owner9')
    guest, b = member('guest9')
    group = admin.json('POST', '/groups', {'name': '协作组'})['id']
    members = f'/groups/{group}/members'
    admin.json('POST', members, {'userId': b})
    parent = owner.json('POST', '/nodes', {'name': '私人'})['id']
    shared = owner.json('POST', '/nodes', {'name': '共享', 'parentId': parent})['id']
    acl = '/api/v1/nodes/' + shared + '/acl'
    tag = owner.expect(owner.request('GET', acl), 200, '读取授权')[0]['ETag']
    rule = dict(principalType='GROUP', principalId=group, perms='rw', inherit=True)
    owner.expect(owner.request('PUT', acl, [rule], {'If-Match': tag}), 200, '授权')
    roots = guest.json('GET', '/nodes/shared-with-me')
    d.check(len(roots) == 1 and roots[0]['id'] == shared and roots[0]['parentId'] is None
            and guest.request('GET', '/api/v1/nodes?parentId=' + parent)[0] == 403, '仅见共享根，私人父级不可读')
    listing = f'/nodes?parentId={shared}&shareRootId={shared}'
    d.check(guest.json('GET', listing) == [], '通过共享上下文进入空目录')
    v1, v2 = d.work / 'one', d.work / 'two'
    v1.write_bytes(os.urandom(8192))
    v2.write_bytes(os.urandom(9216))
    node = str(UUID(guest.upload(shared, 'history.bin', v1)))
    endpoint = '/nodes/' + node
    d.check(d.sql(d.src_db, f"""SELECT n.owner_id='{a}' AND v.created_by='{b}' FROM nodes n
        JOIN file_versions v ON v.node_id=n.id WHERE n.id='{node}'""") == 't'
        and download(guest, endpoint + '/content') == digest(v1.read_bytes()), '上传归目标属主，首版记录实际作者')
    admin.json('DELETE', members + '/' + b)
    d.check(not guest.json('GET', '/nodes/shared-with-me') and all(guest.request('GET', '/api/v1' + p)[0] == 403
            for p in (listing, endpoint + '/content')), '移出组后旧会话、入口、正文一并失权')
    d.check(owner.upload(shared, 'history.bin', v2) == node, '覆盖发布 v2，节点不变')
    moved = owner.json('POST', endpoint + '/move', {'destParentId': parent})
    copy = owner.json('POST', endpoint + '/copy', {'destParentId': shared})['id']
    d.check(moved['id'] == node and moved['parentId'] == parent and copy != node
            and len(owner.json('GET', f'/nodes/{copy}/versions')) == 1
            and download(owner, f'/nodes/{copy}/content') == digest(v2.read_bytes()), '移动保留 ID、复制只取当前版')
    history = endpoint + '/versions/'
    rollback = owner.json('POST', history + '1/rollback', {'expectedCurrentVersionNo': 2})
    d.check(rollback['versionNo'] == 3 and download(owner, endpoint + '/content') == digest(v1.read_bytes()),
            '回滚追加 v3 且为当前版')
    first = trash(owner, copy)
    owner.json('POST', f'/nodes/{copy}/restore')
    second = trash(owner, copy)
    def purge(ts):
        return owner.request('DELETE', f'/api/v1/nodes/{copy}/permanent?' + urlencode({'trashedAt': ts}))[0]
    d.check(purge(first) == 409 and purge(second) == 204, '恢复再回收，拒绝旧批次、按新批次永久删除副本')
    return owner, shared, history, [digest(p.read_bytes()) for p in (v1, v2, v1)]


def poster(d, admin):
    image = d.work / 'fixture.jpg'
    d.resources.command(['ffmpeg', '-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i',
                         'testsrc2=size=160x120', '-frames:v', '1', str(image)], stderr=subprocess.PIPE)
    root = admin.json('POST', '/nodes', {'name': '影像'})['id']
    folder = admin.json('POST', '/nodes', {'name': '相册', 'parentId': root})['id']
    admin.upload(folder, 'sample.jpg', image)
    lib = '/libraries/' + admin.json('POST', '/libraries', dict(name='图库', type='PHOTO', rootNodeId=root), 201)['id']
    enqueue(admin, lib + '/scan')
    item = lib + '/items/' + admin.json('GET', lib + '/items')[0]['id']
    manual = {'title': '人工标题', 'overview': '人工简介'}
    admin.json('PATCH', item, manual)
    path = item + '/poster'
    response = admin.request('PUT', '/api/v1' + path, image.read_bytes(), {'Content-Type': 'image/jpeg'})
    sha = json.loads(admin.expect(response, 200, '海报上传')[1])['posterSha']
    d.check(sha == download(admin, path), '人工海报实际下载 SHA-256 匹配')
    trash(admin, folder)
    scan = enqueue(admin, lib + '/scan')
    d.check(scan['removed'] == 0 and admin.request('GET', '/api/v1' + path)[0] == 404, '回收父目录后重扫隐藏但保留条目')

    def restore():
        admin.json('POST', f'/nodes/{folder}/restore')
        enqueue(admin, lib + '/scan')
        current = admin.json('GET', item)
        d.check(all(current[k] == v for k, v in manual.items()) and current['manualOverride']
                and current['posterSha'] == download(admin, path) == sha, '跨 GC 恢复原条目、人工标题简介和海报哈希')
    return restore


def storage(d, admin, owner, shared, history, hashes):
    def sql(query):
        return d.sql(d.src_db, query)

    def blob(sha):
        return d.work / 'src-data' / 'blobs' / sha[:2] / sha

    def policy(**changes):
        d.resources.verify()
        d.resources.verify_source(d.work / 'src-data')
        setting = {**DEFAULTS, **changes}
        endpoint = '/api/v1' + POLICY
        headers, old = admin.expect(admin.request('GET', endpoint), 200, '读取存储策略')
        tag = headers['ETag']
        headers, body = admin.expect(admin.request('PUT', endpoint, setting, {'If-Match': tag}), 200, '条件写策略')
        d.check(tag and headers['ETag'] and headers['ETag'] != tag and json.loads(body) == setting,
                '策略写入与开关一致，返回新 ETag')
        d.check(admin.request('PUT', endpoint, json.loads(old), {'If-Match': tag})[0] == 412
                and admin.json('GET', POLICY) == setting, '拒绝过期条件且不改动已保存开关')

    seen = set()
    def maintain(kind, preview=True):
        body = {'type': kind} if preview else {'type': kind, 'dryRun': False}
        job = admin.json('POST', MAINTENANCE, body)['jobId']
        result = admin.wait_job(job)
        d.check(job not in seen and result['dryRun'] is preview and not result['failed']
                and not {'BUSY', 'DISABLED'} & result['skipReasons'].keys(),
                f'{kind} 独立新任务成功，模式与策略正确')
        seen.add(job)
        return result

    d.check(admin.json('GET', POLICY) == DEFAULTS and all(admin.request('POST', '/api/v1' + MAINTENANCE,
            {'type': kind, 'dryRun': False})[0] == 409 for kind in ('TRASH', 'GC')), '默认 30 天；关闭时两种实删均拒绝')
    orphan = d.work / 'expire'
    orphan.write_bytes(os.urandom(5120))
    sha = digest(orphan.read_bytes())
    node = str(UUID(owner.upload(shared, 'expire.bin', orphan)))
    trash(owner, node)
    d.check(maintain('TRASH')['candidates'] == 0, '未到期项受保护')
    d.check(sql(f"UPDATE nodes SET trashed_at=now()-interval '31 days' WHERE id='{node}' "
                f"AND trashed_at IS NOT NULL RETURNING id") == node, '仅推进指定回收夹具')
    trial = maintain('TRASH')
    exists = f"SELECT count(*) FROM nodes WHERE id='{node}'"
    d.check(trial['candidates'] == 1 and not trial['deleted'] and sql(exists) == '1', '到期预览不删')
    policy(trashEnabled=True)
    purged = maintain('TRASH', False)
    policy()
    d.check(purged['deleted'] == 1 and not purged['deletedBytes'] and sql(exists) == '0'
            and digest(blob(sha).read_bytes()) == sha, '过期按树清除元数据、不释放块')
    preview = maintain('GC')
    d.check(preview['candidates'] == 1 and not preview['deleted'] and blob(sha).exists(), 'GC 首轮预览只登记孤块')
    policy(gcEnabled=True)
    early = maintain('GC', False)
    d.check(early['skipReasons'].get('GRACE') == 1 and not early['deleted'] and blob(sha).exists(), '未满 24h 实删仍保护')
    d.check(sql(f"UPDATE gc_candidates SET first_seen=now()-interval '25 hours' WHERE kind='BLOB' "
                f"AND sha='{sha}' AND epoch=(SELECT epoch FROM gc_epoch) RETURNING sha") == sha, '仅推进该孤块本代证据')
    mature = maintain('GC')
    d.check(not mature['deleted'] and blob(sha).exists(), '证据到期后预览仍不删')
    collected = maintain('GC', False)
    policy()
    d.check(collected['deleted'] == 1 and collected['deletedBytes'] == orphan.stat().st_size
            and not blob(sha).exists() and sql(f"SELECT count(*) FROM gc_candidates WHERE sha='{sha}'") == '0',
            '另轮复查实删孤块、清候选并核对字节')
    d.check([download(owner, history + str(i) + '/content') for i in range(1, 4)] == hashes
            and all(digest(blob(h).read_bytes()) == h for h in hashes), 'GC 后 v1=v3、v2 历史共享块与下载哈希均保留')
    actions = sql('SELECT DISTINCT action FROM audit_events').splitlines()
    d.check({'GROUP_MEMBER_REMOVE', 'ACL_UPDATE', 'NODE_MOVE', 'NODE_COPY', 'VERSION_ROLLBACK', 'NODE_RESTORE',
             'NODE_PURGE', 'STORAGE_POLICY', 'TRASH_EXPIRE', 'STORAGE_GC_BATCH', 'STORAGE_GC'} <= set(actions)
            and sql(f"SELECT count(*) FROM audit_events WHERE resource_id='{node}' AND action='NODE_PURGE' "
                    "AND detail->>'expiredOnly'='true'") == '1', '审计含操作链及指定过期批次')


def workflow(d):
    d.stage = '准备 V15 源卷'
    d.prepare()
    print('回环隔离：PostgreSQL', d.report['environment']['postgresVersion'].split()[0], 'JDK 21', flush=True)
    admin = d.source()
    admin.login('admin', d.admin_password)
    d.stage = '共享与版本'
    context = sharing(d, admin)
    d.stage = '媒体与海报'
    restore = poster(d, admin)
    d.stage = '过期与 GC'
    storage(d, admin, *context)
    restore()
    result = enqueue(admin, '/backup/scrub/run')
    run = next(r for r in admin.json('GET', '/backup/scrub/runs') if r['id'] == result['runId'])
    d.check(run['status'] == 'SUCCESS' and run['blobsMissing'] == run['blobsCorrupted'] == 0
            and run['blobsChecked'] == 3, '实删后独立巡检全部三个保留块，零损坏零缺失')
    print(f"M6a PASS={len(d.report['assertions'])} FAIL=0 SKIP=0", flush=True)


def regression(d):
    d.prepare()
    # Agent 没有自定义 finalName；只复制本轮强制重建的版本包，不让旧脚本在 target 中择包。
    agent = SCRIPTS.parent / 'agent'
    version = ElementTree.parse(agent / 'pom.xml').findtext('{*}version')
    safe(version and re.fullmatch(r'[A-Za-z0-9._-]+', version))
    d.package('agent', '-Dmaven.jar.forceCreation=true')
    agent_jar = d.work / 'pnas-agent.jar'
    shutil.copyfile(agent / 'target' / f'pnas-agent-{version}.jar', agent_jar)
    d.admin_password = 'admin-secret'  # 仅旧脚本要求，使用另一新库和数据根
    admin = d.source()
    passed = True
    for phase in ('m2', 'm3', 'm4', 'm5a', 'm5b'):
        d.resources.verify()
        safe(admin.request('GET', '/actuator/health')[0] == 200)
        cmd = ['bash', str(SCRIPTS / f'acceptance-{phase}.sh')]
        env = dict(os.environ, JAVA_HOME=str(d.java.parent.parent))
        if phase == 'm4':
            env['AGENT_JAR'] = str(agent_jar)
        if phase == 'm5b':
            env['BASE_URL'] = admin.base
        else:
            cmd.append(admin.base)
        child = d.resources.spawn(cmd, cwd=d.work, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                  text=True, errors='replace')
        output, _ = child.communicate()
        count, failed = summary(child.returncode, output)
        passed &= not failed
        skip = '4（TLS、301、同库重启、真实 Webhook）' if phase == 'm5b' else '0'
        print(f'{phase} PASS={count} FAIL={failed} SKIP={skip}', flush=True)
    d.stop('src')
    return passed


def acceptance(new_drill, full):
    d = new_drill()
    try:
        workflow(d)
    except Exception as error:
        import traceback
        line = traceback.extract_tb(error.__traceback__)[-1].lineno
        print(f"M6a PASS={sum(x['status']=='PASS' for x in d.report['assertions'])} FAIL=1 "
              f"阶段={d.stage} 类型={type(error).__name__} 行={line}", flush=True)
        return 1
    d.stop('src')
    if not full:
        return 0
    passed = regression(new_drill())
    recovery = new_drill()
    status = recovery.finish()
    counts = recovery.report['summary']
    print(f"恢复 PASS={counts['PASS']} FAIL={counts['FAIL']} SKIP=0 RTO秒={recovery.report['rtoSeconds']}")
    return int(not passed or status != 0)
