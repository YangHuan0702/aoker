package com.aoker.platform.database;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ApplicationDatabaseProvisioner {
    private static final Pattern JDBC_URL = Pattern.compile("^(jdbc:postgresql://[^/]+/)[^?]*(\\?.*)?$");
    private final DataSource dataSource;
    private final String jdbcUrl;
    private final String username;

    public ApplicationDatabaseProvisioner(DataSource dataSource,
            @Value("${spring.datasource.url}") String jdbcUrl,
            @Value("${spring.datasource.username}") String username) {
        this.dataSource = dataSource;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
    }

    public Map<String, String> provision(String systemId) {
        if (systemId == null || !systemId.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid systemId");
        }
        try {
            String databaseName = databaseName(systemId);
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(true);
                boolean exists;
                try (Statement statement = connection.createStatement();
                     ResultSet found = statement.executeQuery("SELECT 1 FROM pg_database WHERE datname = '" + databaseName + "'")) {
                    exists = found.next();
                }
                if (!exists) try (Statement statement = connection.createStatement()) {
                    statement.execute("CREATE DATABASE \"" + databaseName + "\" OWNER \"" + quoteIdentifier(username) + "\"");
                }
            }
            Matcher matcher = JDBC_URL.matcher(jdbcUrl);
            if (!matcher.matches()) throw new IllegalStateException("Platform PostgreSQL URL is not a supported JDBC URL");
            Map<String, String> result = new LinkedHashMap<>();
            result.put("databaseName", databaseName);
            result.put("databaseUrl", matcher.group(1) + databaseName + (matcher.group(2) == null ? "" : matcher.group(2)));
            result.put("databaseUser", username);
            result.put("databasePasswordEnv", "DATABASE_PASSWORD");
            return result;
        } catch (ResponseStatusException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("Unable to provision application database on the platform PostgreSQL service", error);
        }
    }

    static String databaseName(String systemId) {
        String safe = systemId.toLowerCase().replaceAll("[^a-z0-9_]", "_");
        String name = "app_" + safe;
        return name.length() <= 63 ? name : name.substring(0, 63);
    }

    private static String quoteIdentifier(String value) {
        return value.replace("\"", "\"\"");
    }
}
