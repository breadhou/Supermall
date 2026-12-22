package com.mall.module.seckill.mq;

import com.mall.module.seckill.monitor.SeckillMetrics;
import com.mall.module.seckill.mq.SeckillOrderLock.LockKey;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderLockTest {

    @Mock
    private HikariDataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private SeckillMetrics metrics;

    private SeckillOrderLock lock;

    @BeforeEach
    void setUp() {
        lock = new SeckillOrderLock(dataSource);
        ReflectionTestUtils.setField(lock, "metrics", metrics);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.bindResource(dataSource, new ConnectionHolder(connection));
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.unbindResourceIfPossible(dataSource);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void acquire_shouldAcquireAndReleaseSingleLock() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        PreparedStatement releaseStmt = mock(PreparedStatement.class);
        ResultSet releaseRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(1);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseStmt);
        when(releaseStmt.executeQuery()).thenReturn(releaseRs);
        when(releaseRs.next()).thenReturn(true);
        when(releaseRs.getInt(1)).thenReturn(1);

        lock.acquire(10L, 1L);

        verify(acquireStmt).setString(1, "seckill:10:1");
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        verify(releaseStmt).setString(1, "seckill:10:1");
        verify(metrics).recordLockRelease(anyLong());
        verify(dataSource, never()).evictConnection(connection);
    }

    @Test
    void acquireBatch_shouldAcquireAndReleaseAllInSingleRoundTripEach() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        PreparedStatement releaseStmt = mock(PreparedStatement.class);
        ResultSet releaseRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(1);
        when(acquireRs.getInt(2)).thenReturn(1);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?), RELEASE_LOCK(?)")).thenReturn(releaseStmt);
        when(releaseStmt.executeQuery()).thenReturn(releaseRs);
        when(releaseRs.next()).thenReturn(true);
        when(releaseRs.getInt(1)).thenReturn(1);
        when(releaseRs.getInt(2)).thenReturn(1);

        LockKey k1 = new LockKey(10L, 1L);
        LockKey k2 = new LockKey(10L, 2L);
        Set<LockKey> acquired = lock.acquireBatch(List.of(k1, k2));

        assertEquals(Set.of(k1, k2), acquired);
        verify(acquireStmt).setString(1, "seckill:10:1");
        verify(acquireStmt).setString(2, "seckill:10:2");
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        verify(releaseStmt).setString(1, "seckill:10:1");
        verify(releaseStmt).setString(2, "seckill:10:2");
        verify(metrics, times(1)).recordLockRelease(anyLong());
        verify(dataSource, never()).evictConnection(connection);
    }

    @Test
    void acquireBatch_shouldSkipBusyKeysAndReleaseOnlyAcquiredKeys() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        PreparedStatement releaseStmt = mock(PreparedStatement.class);
        ResultSet releaseRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(0);
        when(acquireRs.getInt(2)).thenReturn(1);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseStmt);
        when(releaseStmt.executeQuery()).thenReturn(releaseRs);
        when(releaseRs.next()).thenReturn(true);
        when(releaseRs.getInt(1)).thenReturn(1);

        LockKey busyKey = new LockKey(10L, 1L);
        LockKey okKey = new LockKey(10L, 2L);
        Set<LockKey> acquired = lock.acquireBatch(List.of(busyKey, okKey));

        assertEquals(Set.of(okKey), acquired);
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        verify(releaseStmt).setString(1, "seckill:10:2");
        verify(metrics).recordLockRelease(anyLong());
        verify(dataSource, never()).evictConnection(connection);
    }

    @Test
    void acquireBatch_shouldEvictConnectionAndThrowWhenGetLockReturnsNull() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(1);
        when(acquireRs.getInt(2)).thenReturn(0);
        when(acquireRs.wasNull()).thenReturn(false, true);

        assertThrows(IllegalStateException.class,
                () -> lock.acquireBatch(List.of(new LockKey(10L, 1L), new LockKey(10L, 2L))));

        verify(dataSource).evictConnection(connection);
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    @Test
    void acquireBatch_shouldEvictConnectionWhenReleaseLockFails() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        PreparedStatement releaseStmt = mock(PreparedStatement.class);
        ResultSet releaseRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(1);
        when(acquireRs.getInt(2)).thenReturn(1);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?), RELEASE_LOCK(?)")).thenReturn(releaseStmt);
        when(releaseStmt.executeQuery()).thenReturn(releaseRs);
        when(releaseRs.next()).thenReturn(true);
        when(releaseRs.getInt(1)).thenReturn(1);
        when(releaseRs.getInt(2)).thenReturn(0);

        lock.acquireBatch(List.of(new LockKey(10L, 1L), new LockKey(10L, 2L)));
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));

        verify(dataSource).evictConnection(connection);
        verify(metrics).recordLockRelease(anyLong());
    }

    @Test
    void acquireBatch_shouldDelegateSingleKeyAndReturnEmptyOnBusy() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(0);

        Set<LockKey> acquired = lock.acquireBatch(List.of(new LockKey(10L, 1L)));

        assertTrue(acquired.isEmpty());
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    @Test
    void acquireBatch_shouldRequireActiveTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(false);

        assertThrows(IllegalStateException.class,
                () -> lock.acquireBatch(List.of(new LockKey(10L, 1L))));
    }

    @Test
    void acquireBatch_shouldReturnEmptyWhenAllKeysAreBusyWithoutRegisteringSynchronization() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(0);
        when(acquireRs.getInt(2)).thenReturn(0);

        Set<LockKey> acquired = lock.acquireBatch(List.of(new LockKey(10L, 1L), new LockKey(10L, 2L)));

        assertTrue(acquired.isEmpty());
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
        verify(connection, never()).prepareStatement("SELECT RELEASE_LOCK(?), RELEASE_LOCK(?)");
    }

    @Test
    void acquireBatch_shouldThrowOnReleaseSqlExceptionAndEvictConnection() throws Exception {
        PreparedStatement acquireStmt = mock(PreparedStatement.class);
        ResultSet acquireRs = mock(ResultSet.class);
        PreparedStatement releaseStmt = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0), GET_LOCK(?, 0)")).thenReturn(acquireStmt);
        when(acquireStmt.executeQuery()).thenReturn(acquireRs);
        when(acquireRs.next()).thenReturn(true);
        when(acquireRs.getInt(1)).thenReturn(1);
        when(acquireRs.getInt(2)).thenReturn(1);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?), RELEASE_LOCK(?)")).thenReturn(releaseStmt);
        when(releaseStmt.executeQuery()).thenThrow(new SQLException("connection reset"));

        lock.acquireBatch(List.of(new LockKey(10L, 1L), new LockKey(10L, 2L)));
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(dataSource).evictConnection(connection);
        verify(metrics).recordLockRelease(anyLong());
    }
}
