package com.am.server.config;

import com.am.server.common.QueryObservation;
import com.mysql.cj.exceptions.ExceptionInterceptor;
import com.mysql.cj.log.Log;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Properties;

/**
 * 只把异常事实汇入当前请求的 QueryObservation，不改变异常传播。
 */
public final class QueryTimingExceptionInterceptor implements ExceptionInterceptor {

    @Override
    public ExceptionInterceptor init(Properties props, Log log) {
        return new QueryTimingExceptionInterceptor();
    }

    @Override
    public Exception interceptException(Exception exception) {
        QueryObservation observation = QueryObservation.current();
        if (observation != null) {
            boolean timeout = isTimeout(exception);
            boolean userCancel = !timeout && isUserCancelled(exception);
            observation.recordException(timeout, userCancel);
        }
        return exception;
    }

    private static boolean isTimeout(Exception exception) {
        Throwable t = exception;
        while (t != null) {
            if (t instanceof java.sql.SQLTimeoutException) return true;
            if (t instanceof java.sql.SQLException sql && sql.getErrorCode() == 3024) return true;
            t = t.getCause();
        }
        return false;
    }

    private static boolean isUserCancelled(Exception exception) {
        if (exception instanceof com.mysql.cj.jdbc.exceptions.MySQLStatementCancelledException) return true;
        if (exception instanceof java.sql.SQLException sql) return sql.getErrorCode() == 1317;
        return false;
    }

    @Override public void destroy() {}
}
