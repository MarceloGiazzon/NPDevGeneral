package com.finalexec.db;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * H2 standing in for a server engine. It reports that engine's product name, so the platform picks that
 * engine's dialect, and keeps the one driver behaviour H2 does not have:
 * <ul>
 *   <li>MySQL: a UUID object is Java-serialized by the driver, so here it is refused;</li>
 *   <li>SQL Server: a zone-less Timestamp is sent as local wall clock and a DATETIMEOFFSET column takes
 *   it as UTC.</li>
 * </ul>
 */
public final class ServerEngineStandIn {

    private ServerEngineStandIn() {
    }

    public static DataSource mysql(String h2Url) {
        return standIn(h2Url, "MySQL");
    }

    public static DataSource sqlServer(String h2Url) {
        return standIn(h2Url, "Microsoft SQL Server");
    }

    private static DataSource standIn(String h2Url, String product) {
        return proxy(DataSource.class, (self, method, args) -> {
            if ("getConnection".equals(method.getName())) {
                return connection(DriverManager.getConnection(h2Url), product);
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }

    private static Connection connection(Connection real, String product) {
        return proxy(Connection.class, (self, method, args) -> {
            if ("getMetaData".equals(method.getName())) {
                return metaData(real.getMetaData(), product);
            }
            Object result = invoke(method, real, args);
            return result instanceof PreparedStatement statement
                    ? statement(statement, (Connection) self, product)
                    : result;
        });
    }

    private static DatabaseMetaData metaData(DatabaseMetaData real, String product) {
        return proxy(DatabaseMetaData.class, (self, method, args) ->
                "getDatabaseProductName".equals(method.getName()) ? product : invoke(method, real, args));
    }

    private static PreparedStatement statement(PreparedStatement real, Connection connection, String product) {
        return proxy(PreparedStatement.class, (self, method, args) -> {
            String name = method.getName();
            if ("getConnection".equals(name)) {
                return connection;
            }
            if ("MySQL".equals(product) && "setObject".equals(name) && args[1] instanceof UUID) {
                throw new SQLException("a UUID object would reach MySQL as serialized bytes; bind it through SqlIds");
            }
            if (!"MySQL".equals(product) && "setTimestamp".equals(name) && args.length == 2 && args[1] != null) {
                Timestamp value = (Timestamp) args[1];
                real.setObject((Integer) args[0], value.toLocalDateTime().atOffset(ZoneOffset.UTC));
                return null;
            }
            return invoke(method, real, args);
        });
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }
}
