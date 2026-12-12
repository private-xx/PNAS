create index ix_nodes_trash_batch on nodes (trashed_at, id) where trashed_at is not null;
-- V5 只覆盖活动子项，整树遍历和自引用外键检查也要找到独立回收项。
create index ix_nodes_parent_all on nodes (parent_id);
create index ix_upload_sessions_dest_state on upload_sessions (dest_parent_id, state);
