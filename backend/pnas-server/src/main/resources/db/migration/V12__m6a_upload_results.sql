-- 只保留提交时的标识，不以外键阻止清除，也不按旧文件名回填历史结果。
-- 旧 OPEN 从升级时刻开始计算空闲时间，而非沿用可能很早的创建时间。
alter table upload_sessions
    add column completed_node_id uuid,
    add column completed_version_id uuid,
    add column completed_dedup boolean,
    add column last_activity_at timestamptz not null default now();
