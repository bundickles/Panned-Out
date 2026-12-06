import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

interface PropertiesStore {
    interface Request extends AutoCloseable {
        @Override
        void close();
    }

    default Request beginRequest() { return () -> {}; }

    Properties read(Path path) throws IOException;
    void write(Path path, Properties data, String description) throws IOException;
    List<Path> list(Path directory) throws IOException;
}
