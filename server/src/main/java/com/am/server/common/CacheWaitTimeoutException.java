package com.am.server.common;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/** single-flight 等待超时的可识别异常，由全局异常处理器映射为「查询超时」。 */
public class CacheWaitTimeoutException extends RuntimeException {
    public CacheWaitTimeoutException(Object key, Duration waitTimeout, TimeoutException cause) {
        super("single-flight wait timeout for key " + key + " after " + waitTimeout.toMillis() + "ms", cause);
    }
}
