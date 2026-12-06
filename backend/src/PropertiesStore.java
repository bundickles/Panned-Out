import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

interface PropertiesStore {
    interface Request extends AutoCloseable {
        @Override
        void close();
    }

    default Request beginRequest() { return () -> {}; }

    default <T> T atomic(Supplier<T> operation) { return operation.get(); }

    Properties read(Path path) throws IOException;
    void write(Path path, Properties data, String description) throws IOException;
    boolean delete(Path path) throws IOException;
    List<Path> list(Path directory) throws IOException;
}
