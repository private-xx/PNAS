-- V12 已为旧 OPEN 从升级时刻初始化 last_activity_at。V5/V8 已覆盖清单和块哈希。
create index ix_upload_open_activity on upload_sessions(last_activity_at, id) where state='OPEN';
create index ix_upload_open_hashes on upload_sessions using gin
    (jsonb_path_query_array(chunk_hashes, '$.*')) where state='OPEN';
create index ix_library_poster on library_items(poster_sha) where poster_sha is not null;

-- 异常后只切换一次证据代次，保留旧行供核查，但任何旧行都不再有删除资格。
create table gc_epoch (
    singleton boolean primary key check (singleton),
    epoch uuid not null
);
insert into gc_epoch values (true, gen_random_uuid());

create table gc_candidates (
    kind text not null,
    sha text not null check (sha ~ '^[0-9a-f]{64}$'),
    variant text not null,
    first_seen timestamptz not null,
    identity text not null check (identity ~ '^[0-9a-f]{64}$'),
    bytes bigint not null check (bytes >= 0),
    epoch uuid not null,
    first_scan uuid not null,
    last_scan uuid not null,
    primary key (kind, sha, variant),
    check ((kind='THUMB' and variant in ('256','512')) or (kind in ('BLOB','HLS','POSTER') and variant=''))
);
create index ix_gc_recheck on gc_candidates(last_scan, first_seen);

-- 即使两轮之间引用已再次释放，也不能沿用旧的无引用时间。触发器与发布同事务，
-- 涵盖去重命中、批量复制和回滚；不把候选是否存在当作引用查询的替代品。
create function invalidate_gc_candidate() returns trigger language plpgsql set search_path from current as $$
begin
    if tg_table_name='version_chunks' then
        delete from gc_candidates where kind='BLOB' and sha=new.blob_hash;
    elsif tg_table_name='file_versions' then
        delete from gc_candidates where kind in ('THUMB','HLS') and sha=new.manifest_sha256;
    elsif tg_table_name='library_items' then
        delete from gc_candidates where kind='POSTER' and sha=new.poster_sha;
    elsif new.state='OPEN' then
        delete from gc_candidates where kind='BLOB' and sha in (select value from jsonb_each_text(new.chunk_hashes));
    end if;
    return new;
end $$;
create trigger gc_chunk after insert or update of blob_hash on version_chunks
    for each row execute function invalidate_gc_candidate();
create trigger gc_version after insert or update of manifest_sha256 on file_versions
    for each row execute function invalidate_gc_candidate();
create trigger gc_poster after insert or update of poster_sha on library_items
    for each row when (new.poster_sha is not null) execute function invalidate_gc_candidate();
create trigger gc_upload after insert or update of state, chunk_hashes on upload_sessions
    for each row execute function invalidate_gc_candidate();
