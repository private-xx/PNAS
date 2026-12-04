create index ix_file_versions_manifest_sha on file_versions (manifest_sha256);
create index ix_nodes_parent_active on nodes (parent_id) where trashed_at is null;
