create table outbound_backup_targets (
    id uuid primary key default gen_random_uuid(),
    name text not null unique,
    kind text not null default 'LOCAL_DIR' check (kind in ('LOCAL_DIR')),
    path text not null,
    retention_count int not null default 7 check (retention_count >= 1),
    interval_hours int not null default 24 check (interval_hours >= 1),
    enabled boolean not null default true,
    last_run_at timestamptz,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create table outbound_backup_runs (
    id uuid primary key default gen_random_uuid(),
    target_id uuid not null references outbound_backup_targets(id) on delete cascade,
    trigger_mode text not null check (trigger_mode in ('MANUAL', 'SCHEDULED')),
    status text not null check (status in ('RUNNING', 'SUCCESS', 'FAILED')),
    snapshot_id text,
    started_at timestamptz not null default now(),
    finished_at timestamptz,
    db_bytes bigint not null default 0,
    blobs_total int not null default 0,
    blobs_copied int not null default 0,
    blobs_skipped int not null default 0,
    bytes_copied bigint not null default 0,
    pruned_snapshots int not null default 0,
    error text
);
create index ix_outbound_runs_target_started on outbound_backup_runs (target_id, started_at desc);

create table scrub_runs (
    id uuid primary key default gen_random_uuid(),
    status text not null check (status in ('RUNNING', 'SUCCESS', 'CORRUPTED', 'FAILED')),
    started_at timestamptz not null default now(),
    finished_at timestamptz,
    blobs_checked int not null default 0,
    blobs_missing int not null default 0,
    blobs_corrupted int not null default 0,
    detail jsonb not null default '{}'::jsonb,
    error text
);
create index ix_scrub_runs_started on scrub_runs (started_at desc);

create table notifications (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references users(id) on delete cascade,
    level text not null check (level in ('INFO', 'WARN', 'CRITICAL')),
    category text not null,
    title text not null,
    body text not null default '',
    dedupe_key text,
    read_at timestamptz,
    created_at timestamptz not null default now()
);
create index ix_notifications_user_created on notifications (user_id, created_at desc, id desc);
create index ix_notifications_user_unread on notifications (user_id, created_at desc, id desc) where read_at is null;
create index ix_notifications_dedupe on notifications (user_id, dedupe_key, created_at desc) where dedupe_key is not null;
