-- 只允许离线核对源卷后显式登记。新建和升级都不能把启动时看到的目录当作依据。
-- 登记前停所有实例，关闭两项实删，独立核验挂载和库卷配对。在源根独占新建零字节普通文件
-- .pnas-source-<新随机 UUID>（小写、单链接）。按应用所在挂载命名空间的 lstat 记录 UUID、
-- 根 st_dev，以及根、标识、blobs、derived、derived/thumbs 的 st_ino；所有项必须在同设备。
-- 恢复先清除旧绑定、候选和遗留维护任务，重新登记、重新预览，不得复用备份里的标识。
create table gc_source (
    singleton boolean primary key default true check (singleton),
    source_id uuid not null,
    device bigint not null,
    root_inode bigint not null,
    marker_inode bigint not null,
    blobs_inode bigint not null,
    derived_inode bigint not null,
    thumbs_inode bigint not null
);

update app_settings set value = value || '{"gcEnabled":false}'::jsonb, updated_at = now()
    where key='storage.policy' and value->'gcEnabled'='true'::jsonb;
update gc_epoch set epoch=gen_random_uuid();

-- 更换绑定后，保留旧证据供排查，但绝不能沿用计时。恢复操作须先停服务、关两开关。
create function reset_gc_source_epoch() returns trigger language plpgsql set search_path from current as $$
begin
    if exists (select 1 from app_settings where key='storage.policy' and
               (value->'gcEnabled'='true'::jsonb or value->'trashEnabled'='true'::jsonb)) then
        raise exception '登记源卷之前须关闭两项实删';
    end if;
    update gc_epoch set epoch=gen_random_uuid();
    return null;
end $$;
create trigger reset_gc_source_epoch after insert or update or delete or truncate on gc_source
    for each statement execute function reset_gc_source_epoch();
