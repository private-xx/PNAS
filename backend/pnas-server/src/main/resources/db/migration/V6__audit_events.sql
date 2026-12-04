create table audit_events (
    id uuid primary key default gen_random_uuid(),
    at timestamptz not null default now(),
    actor_id uuid,
    action text not null,
    resource_type text not null,
    resource_id text,
    ip text,
    detail jsonb not null default '{}'::jsonb
);

create index ix_audit_events_at on audit_events (at desc, id desc);
create index ix_audit_events_actor_at on audit_events (actor_id, at desc, id desc);
create index ix_audit_events_action_at on audit_events (action, at desc, id desc);

create function pnas_forbid_audit_mutation() returns trigger
language plpgsql
as $$
begin
    raise exception 'audit_events is append-only';
end;
$$;

create trigger audit_events_append_only
    before update or delete on audit_events
    for each row execute function pnas_forbid_audit_mutation();
