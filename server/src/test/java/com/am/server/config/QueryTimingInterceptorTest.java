package com.am.server.config;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.conf.RuntimeProperty;
import com.mysql.cj.NativeSession;
import com.mysql.cj.Query;
import com.mysql.cj.QueryAttributesBindings;
import com.mysql.cj.protocol.Resultset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.function.Supplier;
import java.util.Timer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryTimingInterceptorTest {

    @AfterEach
    void clear() {
        QueryObservation.start().close();
        QueryBudget.clear();
    }

    @SuppressWarnings("unchecked")
    private Resultset resultset() {
        return Mockito.mock(Resultset.class);
    }

    private Query query(long timeout) {
        Query q = Mockito.mock(Query.class);
        NativeSession session = Mockito.mock(NativeSession.class);
        Timer timer = Mockito.mock(Timer.class);
        Mockito.when(session.getCancelTimer()).thenReturn(timer);
        PropertySet propertySet = Mockito.mock(PropertySet.class);
        RuntimeProperty<Boolean> killConnection = Mockito.mock(RuntimeProperty.class);
        Mockito.when(killConnection.getValue()).thenReturn(false);
        Mockito.when(propertySet.getBooleanProperty(Mockito.any(PropertyKey.class))).thenReturn(killConnection);
        Mockito.when(session.getPropertySet()).thenReturn(propertySet);
        Mockito.when(q.getSession()).thenReturn(session);
        Mockito.when(q.getTimeoutInMillis()).thenReturn(timeout);
        Mockito.when(q.getExecuteTime()).thenReturn(1_000_000L);
        return q;
    }

    @Test
    void appliesRemainingBudgetWithoutIncreasingExistingTimeout() {
        QueryTimingInterceptor interceptor = new QueryTimingInterceptor();
        Query q = query(5000);
        QueryObservation.start();
        QueryBudget.startAtNanos(20, 0);
        Supplier<String> sql = () -> "select 1";
        assertThat((Object) interceptor.preProcess(sql, q)).isNull();
        org.mockito.ArgumentCaptor<Long> captor = org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(q).setTimeoutInMillis(captor.capture());
        assertThat(captor.getValue()).isBetween(1L, 20L);
        interceptor.postProcess(sql, q, resultset(), null);
        assertThat(QueryObservation.current().close().sqlCount()).isEqualTo(1);

    }

    @Test
    void doesNotOverrideShorterTimeout() {
        QueryBudget.start(20000);
        Query q = query(1);
        QueryObservation.start();
        QueryTimingInterceptor interceptor = new QueryTimingInterceptor();
        interceptor.preProcess(() -> "select 1", q);
        verify(q, Mockito.never()).setTimeoutInMillis(Mockito.anyLong());
        interceptor.postProcess(() -> "select 1", q, resultset(), null);
    }
}
