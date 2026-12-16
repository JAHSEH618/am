package com.am.server.config;

import com.am.server.common.QueryBudget;
import com.am.server.common.QueryObservation;
import com.mysql.cj.jdbc.exceptions.MySQLStatementCancelledException;
import com.mysql.cj.jdbc.exceptions.MySQLTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "AIWATCH_TEST_MYSQL_URL", matches = ".+")
class MySqlTimeoutIntegrationTest {

    private java.sql.Connection connection;
    private QueryObservation observation;

    @BeforeEach
    void setUp() throws Exception {
        Properties props = new Properties();
        props.setProperty("user", "am");
        props.setProperty("password", "am");
        props.setProperty("queryInterceptors", QueryTimingInterceptor.class.getName());
        props.setProperty("exceptionInterceptors", QueryTimingExceptionInterceptor.class.getName());
        connection = DriverManager.getConnection(System.getenv("AIWATCH_TEST_MYSQL_URL"), props);
        observation = QueryObservation.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) connection.close();
        observation.close();
        QueryBudget.clear();
    }

    @Test
    void normalFastQueryKeepsWorking() throws Exception {
        com.mysql.cj.jdbc.JdbcConnection jdbcConnection = (com.mysql.cj.jdbc.JdbcConnection) connection;
        assertThat(jdbcConnection.getQueryInterceptorsInstances()).isNotEmpty();
        assertThat(jdbcConnection.getPropertySet().getStringProperty(com.mysql.cj.conf.PropertyKey.queryInterceptors).getStringValue()).contains(QueryTimingInterceptor.class.getName());
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        QueryObservation.QuerySummary summary = observation.summary();
        assertThat(summary.sqlCount()).isEqualTo(1);
        assertThat(summary.errorCount()).isEqualTo(0);
    }

    @Test
    void slowQueryStopsAndConnectionCanBeReused() throws Exception {
        QueryBudget.start(100);
        long start = System.nanoTime();
        try (Statement statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery("SELECT SLEEP(2)"))
                    .isInstanceOfAny(MySQLTimeoutException.class, MySQLStatementCancelledException.class);
            QueryObservation.QuerySummary summary = observation.summary();
            assertThat(summary.timeoutCount()).isEqualTo(1);
            assertThat(summary.cancelledCount()).isEqualTo(1);
        }
        assertThat(System.nanoTime() - start).isLessThan(Duration.ofSeconds(1).toNanos());

        // Connector/J 普通 timeout 不主动关闭连接，连接可继续使用；新请求有新的预算。
        QueryBudget.start(2000);
        assertThatCode(() -> {
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT 42")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(42);
            }
        }).doesNotThrowAnyException();
    }

    @Test
    void successfulUpdatesAreNotCountedAsFailures() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TEMPORARY TABLE query_budget_probe (id INT PRIMARY KEY, v INT)");
            statement.executeUpdate("INSERT INTO query_budget_probe VALUES (1, 1)");
            statement.executeUpdate("UPDATE query_budget_probe SET v = 2");
        }
        QueryObservation.QuerySummary summary = observation.summary();
        assertThat(summary.errorCount()).isZero();
        assertThat(summary.sqlCount()).isEqualTo(3);
    }

    @Test
    void failedStatementsCountOnce() {
        assertThatThrownBy(() -> connection.createStatement().execute("NOT SQL AT ALL"));
        QueryObservation.QuerySummary summary = observation.summary();
        assertThat(summary.errorCount()).isEqualTo(1);
        assertThat(summary.timeoutCount()).isZero();
        assertThat(summary.sqlCount()).isEqualTo(1);
    }

}
