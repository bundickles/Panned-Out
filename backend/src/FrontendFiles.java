import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

final class FrontendFiles implements HttpHandler {
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "woff2", "font/woff2");
    private final Path root;
    private final Path index;

    FrontendFiles(Path root) throws IOException {
        this.root = root.toRealPath();
        this.index = this.root.resolve("index.html").toRealPath();
        if (!index.startsWith(this.root) || !Files.isRegularFile(index)) {
            throw new IOException("Invalid frontend index");
        }
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            boolean head = method.equals("HEAD");
            if (!head && !method.equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            Path file = root.resolve("." + path).normalize();
            if (path.equals("/api") || !file.startsWith(root)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (Files.isRegularFile(file)) {
                file = file.toRealPath();
                if (!file.startsWith(root)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
            } else if (path.startsWith("/assets/") || file.getFileName().toString().contains(".")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            } else {
                file = index;
            }
            String name = file.getFileName().toString();
            String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            long size = Files.size(file);
            exchange.getResponseHeaders().set("Content-Type",
                    CONTENT_TYPES.getOrDefault(extension, "application/octet-stream"));
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
            exchange.sendResponseHeaders(200, head || size == 0 ? -1 : size);
            if (!head && size > 0) {
                Files.copy(file, exchange.getResponseBody());
            }
        } finally {
            exchange.close();
        }
    }
}
