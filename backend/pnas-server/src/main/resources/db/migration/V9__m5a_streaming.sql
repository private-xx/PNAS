create table libraries (
    id uuid primary key default gen_random_uuid(),
    name text not null unique,
    root_node_id uuid not null references nodes(id) on delete cascade,
    type text not null check (type in ('MOVIE', 'TV', 'PHOTO')),
    options jsonb not null default '{}'::jsonb,
    created_by uuid references users(id) on delete set null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create table library_items (
    id uuid primary key default gen_random_uuid(),
    library_id uuid not null references libraries(id) on delete cascade,
    node_id uuid not null references nodes(id) on delete cascade,
    title text not null,
    release_year int,
    season_no int,
    episode_no int,
    overview text not null default '',
    poster_sha text,
    meta jsonb not null default '{}'::jsonb,
    manual_override boolean not null default false,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (library_id, node_id)
);
create index ix_library_items_lib_title on library_items (library_id, title, id);
create index ix_library_items_node on library_items (node_id);

create table transcode_assets (
    id uuid primary key default gen_random_uuid(),
    file_version_id uuid not null unique references file_versions(id) on delete cascade,
    node_id uuid not null references nodes(id) on delete cascade,
    version_sha text not null,
    status text not null check (status in ('PENDING', 'RUNNING', 'READY', 'DIRECT', 'FAILED')),
    video_codec text,
    audio_codec text,
    width int,
    height int,
    duration_ms bigint,
    profiles jsonb not null default '[]'::jsonb,
    error text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);
create index ix_transcode_assets_node on transcode_assets (node_id);
create index ix_transcode_assets_sha on transcode_assets (version_sha);

create table playback_progress (
    user_id uuid not null references users(id) on delete cascade,
    node_id uuid not null references nodes(id) on delete cascade,
    position_sec double precision not null default 0 check (position_sec >= 0),
    duration_sec double precision,
    completed boolean not null default false,
    updated_at timestamptz not null default now(),
    primary key (user_id, node_id)
);
create index ix_playback_progress_user_updated on playback_progress (user_id, updated_at desc);

create table stream_tickets (
    id uuid primary key default gen_random_uuid(),
    token_hash text not null unique,
    user_id uuid not null references users(id) on delete cascade,
    node_id uuid not null references nodes(id) on delete cascade,
    expires_at timestamptz not null,
    created_at timestamptz not null default now()
);
create index ix_stream_tickets_expires on stream_tickets (expires_at);
