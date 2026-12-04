-- Let a scrub resume at the last distinct (blob_hash, size_bytes) without re-sorting the table.
create index ix_version_chunks_blob_hash_size on version_chunks (blob_hash, size_bytes);
