import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

/** Stores the existing repository documents in PostgreSQL, with revision-checked writes. */
final class PostgresPropertiesStore implements PropertiesStore {
    private static final String TABLE = "panned_out_documents";
    private final Path root;
    private final String jdbcUrl;
    private final Properties credentials = new Properties();
    private final ThreadLocal<DatabaseRequest> current = new ThreadLocal<>();

    private static final class Document {
        final long revision;
        final byte[] payload;

        Document(long revision, byte[] payload) {
            this.revision = revision;
            this.payload = payload;
        }
    }

    private static final Document MISSING = new Document(0, null);

    private final class DatabaseRequest {
        private final Map<String, Document> documents = new HashMap<>();
        private Connection connection;

        Connection connection() throws SQLException {
            if (connection == null) {
                connection = DriverManager.getConnection(jdbcUrl, credentials);
            }
            return connection;
        }

        Document document(String key) throws SQLException {
            Document cached = documents.get(key);
            if (cached != null) return cached;
            Document found = MISSING;
            try (PreparedStatement query = connection().prepareStatement(
                    "SELECT revision, payload FROM " + TABLE + " WHERE document_key = ?")) {
                query.setString(1, key);
                try (ResultSet result = query.executeQuery()) {
                    if (result.next()) found = new Document(result.getLong(1), result.getBytes(2));
                }
            }
            documents.put(key, found);
            return found;
        }

        void close() {
            if (connection == null) return;
            try {
                connection.close();
            } catch (SQLException e) {
                System.err.println("Unable to close PostgreSQL connection");
            }
        }
    }

    PostgresPropertiesStore(Path root, String jdbcUrl) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        if (!jdbcUrl.startsWith("jdbc:postgresql://")) {
            throw new IOException("PANNED_OUT_JDBC_URL must be a PostgreSQL JDBC URL");
        }
        this.jdbcUrl = jdbcUrl;
        String user = System.getenv("PANNED_OUT_DB_USER");
        String password = System.getenv("PANNED_OUT_DB_PASSWORD");
        if (user != null) credentials.setProperty("user", user);
        if (password != null) credentials.setProperty("password", password);
        credentials.setProperty("connectTimeout", "10");
        credentials.setProperty("socketTimeout", "20");
        credentials.setProperty("sslmode", "verify-full");
        credentials.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new IOException("The PostgreSQL JDBC driver is missing from the Java classpath", e);
        }
        try (Connection connection = DriverManager.getConnection(jdbcUrl, credentials);
             Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT pg_advisory_xact_lock(1976513637)");
            statement.execute("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "document_key text PRIMARY KEY, revision bigint NOT NULL, payload bytea NOT NULL)");
            connection.commit();
        } catch (SQLException e) {
            throw databaseError("Unable to initialize PostgreSQL storage", e);
        }
    }

    @Override
    public Request beginRequest() {
        DatabaseRequest request = new DatabaseRequest();
        current.set(request);
        return () -> {
            try {
                request.close();
            } finally {
                current.remove();
            }
        };
    }

    @Override
    public Properties read(Path path) throws IOException {
        try {
            Document document = current.get().document(key(path));
            if (document == MISSING) throw new NoSuchFileException(path.toString());
            Properties data = new Properties();
            data.load(new ByteArrayInputStream(document.payload));
            return data;
        } catch (SQLException e) {
            throw databaseError("Unable to read PostgreSQL data", e);
        }
    }

    @Override
    public void write(Path path, Properties data, String description) throws IOException {
        String key = key(path);
        DatabaseRequest request = current.get();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        data.store(output, description);
        byte[] payload = output.toByteArray();
        try {
            Document previous = request.document(key);
            String sql = previous == MISSING
                    ? "INSERT INTO " + TABLE + " (payload, document_key, revision) VALUES (?, ?, 1)"
                            + " ON CONFLICT (document_key) DO NOTHING"
                    : "UPDATE " + TABLE + " SET payload = ?, revision = revision + 1"
                            + " WHERE document_key = ? AND revision = ?";
            try (PreparedStatement update = request.connection().prepareStatement(sql)) {
                update.setBytes(1, payload);
                update.setString(2, key);
                if (previous != MISSING) update.setLong(3, previous.revision);
                if (update.executeUpdate() != 1) {
                    throw new RecipeServer.ApiError(409, "Data changed during this request. Please retry.");
                }
            }
            request.documents.put(key, new Document(previous.revision + 1, payload));
        } catch (SQLException e) {
            throw databaseError("Unable to save PostgreSQL data", e);
        }
    }

    @Override
    public boolean delete(Path path) throws IOException {
        String key = key(path);
        DatabaseRequest request = current.get();
        try {
            Document previous = request.document(key);
            if (previous == MISSING) return false;
            try (PreparedStatement delete = request.connection().prepareStatement(
                    "DELETE FROM " + TABLE + " WHERE document_key = ? AND revision = ?")) {
                delete.setString(1, key);
                delete.setLong(2, previous.revision);
                if (delete.executeUpdate() != 1) {
                    throw new RecipeServer.ApiError(409, "Data changed during this request. Please retry.");
                }
            }
            request.documents.put(key, MISSING);
            return true;
        } catch (SQLException e) {
            throw databaseError("Unable to delete PostgreSQL data", e);
        }
    }

    @Override
    public <T> T atomic(Supplier<T> operation) {
        try {
            Connection connection = current.get().connection();
            connection.setAutoCommit(false);
            try {
                T result = operation.get();
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(databaseError("Unable to roll back PostgreSQL change", rollbackFailure));
                }
                throw failure;
            }
        } catch (SQLException e) {
            throw new UncheckedIOException(databaseError("Unable to commit PostgreSQL changes", e));
        }
    }

    @Override
    public List<Path> list(Path directory) throws IOException {
        String prefix = key(directory) + "/";
        try (PreparedStatement query = current.get().connection().prepareStatement(
                "SELECT document_key FROM " + TABLE + " WHERE starts_with(document_key, ?) ORDER BY document_key")) {
            query.setString(1, prefix);
            try (ResultSet result = query.executeQuery()) {
                List<Path> paths = new ArrayList<>();
                while (result.next()) {
                    String name = result.getString(1).substring(prefix.length());
                    if (!name.contains("/") && name.endsWith(".properties")) paths.add(directory.resolve(name));
                }
                return paths;
            }
        } catch (SQLException e) {
            throw databaseError("Unable to list PostgreSQL data", e);
        }
    }

    private String key(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root)) throw new IOException("Invalid storage path");
        return root.relativize(absolute).toString().replace(java.io.File.separatorChar, '/');
    }

    private IOException databaseError(String message, SQLException e) {
        String detail = e.getMessage() == null ? "" : e.getMessage().lines().findFirst().orElse("");
        detail = detail.replace(jdbcUrl, "[JDBC URL]");
        for (String property : List.of("password", "user")) {
            String value = credentials.getProperty(property);
            if (value != null && !value.isEmpty()) detail = detail.replace(value, "[redacted]");
        }
        detail = detail.replaceAll("(?i)(?:jdbc:)?postgres(?:ql)?://\\S+", "[database URL]")
                .replaceAll("(?i)npg_[A-Za-z0-9_-]+", "[redacted]");
        String cause = e.getCause() == null ? "" : ", cause " + e.getCause().getClass().getSimpleName();
        return new IOException(message + " (SQL state " + e.getSQLState() + cause + "): " + detail);
    }
}
