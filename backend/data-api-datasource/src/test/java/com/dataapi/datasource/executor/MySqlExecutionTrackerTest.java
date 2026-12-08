package com.dataapi.datasource.executor;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySqlExecutionTrackerTest {

    @Test
    void connectionCannotCloseWhileOriginCancellationIsInFlight() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection originConnection = mock(Connection.class);
        Connection controlConnection = mock(Connection.class);
        PreparedStatement originStatement = mock(PreparedStatement.class);
        Statement killStatement = mock(Statement.class);
        when(dataSource.getConnection()).thenReturn(controlConnection);
        when(controlConnection.createStatement()).thenReturn(killStatement);

        CountDownLatch killStarted = new CountDownLatch(1);
        CountDownLatch finishKill = new CountDownLatch(1);
        CountDownLatch closeStarted = new CountDownLatch(1);
        CountDownLatch closeReturned = new CountDownLatch(1);
        doAnswer(invocation -> {
            killStarted.countDown();
            if (!finishKill.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to finish KILL QUERY");
            }
            return true;
        }).when(killStatement).execute("KILL QUERY 42");

        MySqlExecutionTracker tracker = new MySqlExecutionTracker("connection-race");
        tracker.bind(dataSource, 42L, originStatement, originConnection);
        Thread canceller = new Thread(tracker::cancelOnOrigin);
        Thread closer = new Thread(() -> {
            closeStarted.countDown();
            tracker.closeConnection(originConnection, false);
            closeReturned.countDown();
        });

        canceller.start();
        assertThat(killStarted.await(1, TimeUnit.SECONDS)).isTrue();
        closer.start();
        assertThat(closeStarted.await(1, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(closeReturned.await(200, TimeUnit.MILLISECONDS)).isFalse();
        } finally {
            finishKill.countDown();
        }
        canceller.join(2000);
        closer.join(2000);

        assertThat(closeReturned.await(1, TimeUnit.SECONDS)).isTrue();
        verify(originStatement).cancel();
        var order = inOrder(killStatement, originConnection);
        order.verify(killStatement).execute("KILL QUERY 42");
        order.verify(originConnection).close();
    }
}
