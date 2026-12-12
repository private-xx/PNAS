package com.pnas.server.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 在读取旧状态前取得，随调用方事务一起释放。 */
@Component
public class MutationLock {
    private final JdbcTemplate jdbc;

    public MutationLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void acquire() {
        jdbc.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended('pnas:tree-write', 0))",
            Integer.class);
    }
}
