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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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

    public record LockKey(long itemId, long userId) {
    }

    public Set<LockKey> acquireBatch(List<LockKey> keys) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Seckill lock requires a transaction");
        }
        if (keys == null || keys.isEmpty()) {
            return Collections.emptySet();
        }
        List<LockKey> uniqueKeys = new ArrayList<>(new LinkedHashSet<>(keys));
        if (uniqueKeys.size() == 1) {
            LockKey only = uniqueKeys.get(0);
            try {
                acquire(only.itemId(), only.userId());
                return Set.of(only);
            } catch (BusyException busy) {
                return Collections.emptySet();
            }
        }

        List<String> names = new ArrayList<>(uniqueKeys.size());
        for (LockKey key : uniqueKeys) {
            names.add("seckill:" + key.itemId() + ":" + key.userId());
        }
        String acquireSql = buildMultiFunctionSql("GET_LOCK(?, 0)", uniqueKeys.size());
        Connection connection = DataSourceUtils.getConnection(dataSource);
        Set<LockKey> acquiredKeys = new LinkedHashSet<>();
        List<String> acquiredNames = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(acquireSql)) {
            for (int i = 0; i < names.size(); i++) {
                statement.setString(i + 1, names.get(i));
            }
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("GET_LOCK batch did not return a row");
                }
                for (int i = 0; i < uniqueKeys.size(); i++) {
                    int value = result.getInt(i + 1);
                    if (result.wasNull() || (value != 0 && value != 1)) {
                        throw new SQLException("GET_LOCK did not return 0/1");
                    }
                    if (value == 1) {
                        acquiredKeys.add(uniqueKeys.get(i));
                        acquiredNames.add(names.get(i));
                    }
                }
            }
        } catch (SQLException e) {
            evict(connection);
            throw new IllegalStateException("Cannot acquire seckill lock batch", e);
        }

        if (!acquiredNames.isEmpty()) {
            String releaseSql = buildMultiFunctionSql("RELEASE_LOCK(?)", acquiredNames.size());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    long releaseStarted = System.nanoTime();
                    try (PreparedStatement statement = connection.prepareStatement(releaseSql)) {
                        for (int i = 0; i < acquiredNames.size(); i++) {
                            statement.setString(i + 1, acquiredNames.get(i));
                        }
                        try (ResultSet result = statement.executeQuery()) {
                            if (!result.next()) {
                                throw new SQLException("Seckill lock batch release did not return a row");
                            }
                            for (int i = 0; i < acquiredNames.size(); i++) {
                                int released = result.getInt(i + 1);
                                if (result.wasNull() || released != 1) {
                                    throw new SQLException("Seckill lock was not released: " + acquiredNames.get(i));
                                }
                            }
                        }
                    } catch (SQLException e) {
                        log.error("Failed to release seckill advisory locks {}", acquiredNames, e);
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
        return acquiredKeys;
    }

    private static String buildMultiFunctionSql(String expression, int count) {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(expression);
        }
        return sql.toString();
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
