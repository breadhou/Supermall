package com.mall.module.seckill.mq;

import com.zaxxer.hikari.HikariDataSource;
import com.mall.module.seckill.monitor.SeckillMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** A per-user/item MySQL lock held until the enclosing transaction completes. */
@Component
@Slf4j
public class SeckillOrderLock {
    private final DataSource dataSource;

    @Autowired(required = false)
    private SeckillMetrics metrics;

    public SeckillOrderLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void acquire(long itemId, long userId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Seckill lock requires a transaction");
        }
        Connection connection = DataSourceUtils.getConnection(dataSource);
        String name = "seckill:" + itemId + ":" + userId;
        try {
            Integer acquired = query(connection, "SELECT GET_LOCK(?, 0)", name);
            if (Integer.valueOf(0).equals(acquired)) {
                throw new BusyException();
            }
            if (!Integer.valueOf(1).equals(acquired)) {
                throw new SQLException("GET_LOCK did not acquire the lock");
            }
        } catch (SQLException e) {
            evict(connection);
            throw new IllegalStateException("Cannot acquire seckill lock", e);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                long releaseStarted = System.nanoTime();
                try {
                    if (!Integer.valueOf(1).equals(query(connection, "SELECT RELEASE_LOCK(?)", name))) {
                        throw new SQLException("Seckill lock was not released");
                    }
                } catch (SQLException e) {
                    // Returning a still-locked physical connection to the pool would
                    // retain the lock indefinitely. Evict it instead.
                    log.error("Failed to release seckill advisory lock {}", name, e);
                    evict(connection);
                } finally {
                    if (metrics != null) {
                        try {
                            metrics.recordLockRelease(System.nanoTime() - releaseStarted);
                        } catch (RuntimeException e) {
                            log.warn("Unable to record seckill lock release metric", e);
                        }
                    }
                }
            }
        });
    }

    private void evict(Connection connection) {
        if (dataSource instanceof HikariDataSource pool) {
            pool.evictConnection(connection);
        } else {
            try {
                connection.abort(Runnable::run);
            } catch (SQLException exception) {
                log.warn("Could not abort the connection after a seckill lock failure", exception);
            }
        }
    }

    private static Integer query(Connection connection, String sql, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                int value = result.getInt(1);
                return result.wasNull() ? null : value;
            }
        }
    }

    public static class BusyException extends RuntimeException { }
}
