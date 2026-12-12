package com.pnas.server.blobstore;

import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** 源端物理回收的第一层锁，先于树、行和发布锁。 */
@Component
public class MaintenanceLock {
    private static final String KEY = "hashtextextended('pnas:source-maintenance', 0)";
    private final TransactionSynchronization held = new TransactionSynchronization() {};
    private final JdbcTemplate jdbc;
    private final DataSource sessions;
    private Connection readers;
    // 写入由实例监视器串行化；排他探测不能等待正在申请共享锁的线程。
    private volatile int leases;

    public MaintenanceLock(JdbcTemplate jdbc, DataSourceProperties properties) {
        this.jdbc = jdbc;
        // 长流不能借走业务池连接；非池化会话在解锁失败时也会物理关闭。
        this.sessions = new DriverManagerDataSource(properties.determineUrl(), properties.determineUsername(),
            properties.determinePassword());
    }

    public interface Lease extends AutoCloseable {
        @Override void close();

        default int verifyExclusive() {
            throw new IllegalStateException("未持有源数据排他保护");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void sharedUntilCompletion() {
        // 复制一棵树会多次进入 VersionWriter；同步标记跟随事务挂起、恢复和清理。
        if (heldByTransaction()) return;
        jdbc.queryForObject("select 1 from pg_advisory_xact_lock_shared(" + KEY + ")", Integer.class);
        TransactionSynchronizationManager.registerSynchronization(held);
    }

    private boolean heldByTransaction() {
        return TransactionSynchronizationManager.isSynchronizationActive()
            && TransactionSynchronizationManager.getSynchronizations().contains(held);
    }

    /** 同实例的并发读和嵌套读共用一个后端，最后一个使用者释放。租约可以跨线程关闭。 */
    public synchronized Lease shared() {
        // 先登记本机读者，覆盖首个共享会话已获锁但尚未返回就断开的窗口。
        leases++;
        try {
            if (leases == 1) readers = acquire(true).orElseThrow();
            else verifySession(readers, "ShareLock");
        } catch (RuntimeException | Error e) {
            leases--;
            throw e;
        }
        return once(this::releaseShared);
    }

    /** 不重新申请锁：排他等待者可能正排在旧租约后面。只在原会话上验证持锁事实。 */
    private static int verifySession(Connection session, String mode) {
        try (var statement = session.createStatement()) {
            statement.setQueryTimeout(3);
            try (var rows = statement.executeQuery("""
                select pg_backend_pid() where exists(select 1 from pg_locks where pid=pg_backend_pid() and locktype='advisory'
                    and granted and mode='%s' and objsubid=1
                    and (classid::bigint << 32 | objid::bigint) = %s)
                """.formatted(mode, KEY))) {
                if (!rows.next()) {
                    throw new DataAccessResourceFailureException("源数据维护锁已丢失");
                }
                return rows.getInt(1);
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("无法验证源数据维护锁", e);
        }
    }

    private synchronized void releaseShared() {
        if (--leases == 0) {
            var connection = readers;
            readers = null;
            release(connection, true);
        }
    }

    /** 包装尚未打开文件的惰性流。未调度的响应不持资源，开始读取后由调用方连同流一起关闭。 */
    public InputStream protect(InputStream input) {
        return new InputStream() {
            private Lease lease;
            private boolean closed;

            private void beginRead() throws IOException {
                if (closed) throw new IOException("流已关闭");
                if (lease == null && !heldByTransaction()) lease = shared();
            }

            @Override public int read() throws IOException {
                beginRead();
                return input.read();
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                beginRead();
                return input.read(bytes, offset, length);
            }

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try (var release = lease) {
                    input.close();
                }
            }
        };
    }

    /** 排他探测必须使用不同会话，且不能排在共享锁后面等待。 */
    public Optional<Lease> tryExclusive() {
        // 旧读者可能已失去数据库会话。即便 PostgreSQL 允许，也不能在本机回收。
        if (leases != 0) return Optional.empty();
        return acquire(false).flatMap(connection -> {
            if (leases != 0) {
                release(connection, false);
                return Optional.empty();
            }
            return Optional.of(new Lease() {
                private final Lease releaseOnce = once(() -> release(connection, false));
                @Override public int verifyExclusive() { return verifySession(connection, "ExclusiveLock"); }
                @Override public void close() { releaseOnce.close(); }
            });
        });
    }

    private static Lease once(Runnable release) {
        var closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) release.run();
        };
    }

    private Optional<Connection> acquire(boolean shared) {
        String sql = shared ? "select true from pg_advisory_lock_shared(" + KEY + ")"
            : "select pg_try_advisory_lock(" + KEY + ")";
        try {
            Connection connection = sessions.getConnection();
            boolean acquired = false;
            try {
                try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
                    if (!rows.next() || !rows.getBoolean(1)) return Optional.empty();
                }
                acquired = true;
                return Optional.of(connection);
            } finally {
                if (!acquired) connection.close();
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("无法取得源数据维护锁", e);
        }
    }

    private static void release(Connection connection, boolean shared) {
        String unlock = shared ? "pg_advisory_unlock_shared" : "pg_advisory_unlock";
        try (connection; var statement = connection.createStatement();
             var rows = statement.executeQuery("select " + unlock + "(" + KEY + ")")) {
            if (!rows.next() || !rows.getBoolean(1)) throw new IllegalStateException("源数据维护锁已丢失");
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("无法释放源数据维护锁", e);
        }
    }
}
