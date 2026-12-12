create table login_attempts (
    scope text not null check (scope in ('USER', 'IP')),
    key text not null,
    failures int not null default 0,
    lock_level int not null default 0,
    locked_until timestamptz,
    updated_at timestamptz not null default now(),
    primary key (scope, key)
);

create index ix_login_attempts_locked on login_attempts (locked_until) where locked_until is not null;

alter table http_sessions add column client_ip text;
alter table http_sessions add column user_agent text;
alter table http_sessions add column last_seen_at timestamptz;
create index ix_http_sessions_user_active on http_sessions (user_id, created_at desc) where revoked_at is null;

create table app_settings (
    key text primary key,
    value jsonb not null default '{}'::jsonb,
    updated_by uuid references users(id) on delete set null,
    updated_at timestamptz not null default now()
);
