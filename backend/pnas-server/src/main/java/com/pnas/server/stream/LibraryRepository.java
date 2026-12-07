package com.pnas.server.stream;

import com.pnas.server.stream.domain.Library;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface LibraryRepository extends JpaRepository<Library, UUID> {

    List<Library> findAllByOrderByNameAscIdAsc();

    boolean existsByName(String name);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))", nativeQuery = true)
    int lock(String key);
}
