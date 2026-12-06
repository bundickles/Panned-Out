import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/** HTTP API with session authentication and account-scoped recipe storage. */
public class RecipeServer {
    static final class ApiError extends RuntimeException {
        final int status;
        ApiError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        // Keep legacy shared data untouched and use the team's stable default path.
        Path legacy = args.length > 1 ? Path.of(args[1]).toAbsolutePath().normalize()
                : RecipeRepository.defaultStorageFile();
        HttpServer server = createServer(port, legacy, new AiPhotoApi(new GeminiPhotoClient()));
        server.start();
        System.out.println("Recipe API: http://" + bindAddress() + ":" + server.getAddress().getPort());
        System.out.println("Account storage: " + (System.getenv("PANNED_OUT_JDBC_URL") == null
                ? legacy.resolveSibling(legacy.getFileName() + ".accounts") : "PostgreSQL"));
    }

    private static String bindAddress() {
        return System.getenv().getOrDefault("PANNED_OUT_BIND_ADDRESS", "127.0.0.1");
    }

    // Dependency injection keeps endpoint tests independent of Google and real credentials.
    static HttpServer createServer(int port, Path legacy, AiPhotoApi photo) throws IOException {
        Path accounts = legacy.resolveSibling(legacy.getFileName() + ".accounts");
        String jdbcUrl = System.getenv("PANNED_OUT_JDBC_URL");
        if (jdbcUrl == null && Boolean.parseBoolean(System.getenv("PANNED_OUT_REQUIRE_POSTGRES"))) {
            throw new IOException("PANNED_OUT_JDBC_URL is required for this deployment");
        }
        PropertiesStore store = jdbcUrl == null ? new FilePropertiesStore()
                : new PostgresPropertiesStore(accounts, jdbcUrl);
        AuthService auth = new AuthService(accounts, Clock.systemUTC(), store);
        SuggestedRecipeCatalog catalog = SuggestedRecipeCatalog.loadDefault();
        HttpServer server = HttpServer.create(new InetSocketAddress(bindAddress(), port), 0);
        String frontend = System.getenv("PANNED_OUT_FRONTEND_DIR");
        if (frontend != null) {
            server.createContext("/", new FrontendFiles(Path.of(frontend)));
        }
        ChatApi chat = new ChatApi();
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
        server.createContext("/api/", exchange -> {
            try (PropertiesStore.Request ignored = store.beginRequest()) {
                // Cross-origin forms cannot set this header; no CORS permission is granted.
                if (!exchange.getRequestMethod().equals("GET")
                        && (!"1".equals(exchange.getRequestHeaders().getFirst("X-Panned-Out-Request"))
                            || "cross-site".equals(exchange.getRequestHeaders().getFirst("Sec-Fetch-Site"))))
                    throw new ApiError(403, "Request verification failed.");
                if (exchange.getRequestURI().getPath().startsWith("/api/auth/")) {
                    auth.handle(exchange);
                } else if (exchange.getRequestURI().getPath().equals("/api/chat")) {
                    auth.requireSignedIn(exchange);
                    chat.handle(exchange);
                } else if (exchange.getRequestURI().getPath().equals("/api/profile")
                        || exchange.getRequestURI().getPath().equals("/api/settings")) {
                    ProfileSettingsApi.handle(exchange, auth.preferences(exchange));
                } else if (exchange.getRequestURI().getPath().equals("/api/ai/photo-recipe")) {
                    auth.requireSignedIn(exchange);
                    photo.handle(exchange);
                } else if (exchange.getRequestURI().getPath().startsWith("/api/recipes")) {
                    handle(exchange, auth.recipes(exchange), auth.meals(exchange), catalog, store);
                } else if (exchange.getRequestURI().getPath().equals("/api/nutrition/daily")) {
                    DailyNutritionApi.handle(exchange, auth.meals(exchange), auth.recipes(exchange));
                } else if (exchange.getRequestURI().getPath().equals("/api/shopping-list")) {
                    GeneratedShoppingListApi.handle(exchange, auth.meals(exchange), auth.recipes(exchange));
                } else if (exchange.getRequestURI().getPath().startsWith("/api/meals")) {
                    MealPlanApi.handle(exchange, auth.meals(exchange), auth.recipes(exchange));
                } else if (exchange.getRequestURI().getPath().equals("/api/shopping-lists")
                        || exchange.getRequestURI().getPath().startsWith("/api/shopping-lists/")) {
                    ShoppingListApi.handle(exchange, auth.shoppingLists(exchange), auth.meals(exchange));
                } else {
                    respond(exchange, 404, "{\"error\":\"Not found\"}");
                }
            } catch (ApiError e) {
                respond(exchange, e.status, "{\"error\":" + quote(e.getMessage()) + "}");
            } catch (IllegalArgumentException e) {
                respond(exchange, 400, "{\"error\":" + quote(e.getMessage()) + "}");
            } catch (UncheckedIOException | IOException e) {
                respond(exchange, 500, "{\"error\":\"Storage unavailable. Please try again.\"}");
            } finally {
                exchange.close();
            }
        });
        return server;
    }
    private static void handle(HttpExchange exchange, RecipeRepository repository, MealPlanRepository meals,
                               SuggestedRecipeCatalog catalog, PropertiesStore store) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (path.matches("/api/recipes/suggested:[0-9]+/save")) {
            if (!method.equals("POST")) {
                exchange.getResponseHeaders().set("Allow", "POST");
                throw new ApiError(405, "Method not allowed.");
            }
            String suggestedId = path.substring("/api/recipes/".length(), path.length() - "/save".length());
            Recipe original = catalog.original(suggestedId);
            Map<String, String> fields = form(exchange);
            String mealType = required(fields, "mealType");
            if (!java.util.List.of("Breakfast", "Lunch", "Dinner", "Snack").contains(mealType))
                throw new IllegalArgumentException("Choose a valid meal type.");
            synchronized (repository) {
                Recipe existing = repository.getRecipes().stream()
                        .filter(recipe -> suggestedId.equals(recipe.getSuggestedId())).findFirst().orElse(null);
                if (existing != null) { respond(exchange, 200, json(existing)); return; }
                String category = java.util.List.of("High Protein", "Low Calorie", "Keto")
                        .contains(original.getCategory()) ? original.getCategory() : "My Recipes";
                Recipe saved = new Recipe(repository.nextId(), original.getName(), category,
                        original.getDifficulty(), original.getPrepTime(), 0, 0, 0, 0, 0, "",
                        original.getIngredients(), original.getInstructions(), mealType).withSuggestedId(suggestedId);
                repository.addRecipe(saved);
                respond(exchange, 201, json(saved));
            }
            return;
        }
        boolean updating = path.matches("/api/recipes/[0-9]+") && method.equals("PUT");
        if (path.equals("/api/recipes") || updating) {
            if (method.equals("GET") && !updating) {
                String filter = recipeFilter(exchange.getRequestURI().getRawQuery());
                java.util.List<String> results = new java.util.ArrayList<>();
                if (!filter.equals("suggested"))
                    repository.getRecipes().stream().map(RecipeServer::json).forEach(results::add);
                if (!filter.equals("saved")) results.addAll(catalog.jsonRecipes());
                respond(exchange, 200, "[" + String.join(",", results) + "]");
            } else if (method.equals("POST") || updating) {
                Map<String, String> fields = form(exchange);
                String name = required(fields, "name");
                String ingredients = required(fields, "ingredients");
                String instructions = required(fields, "instructions");
                String category = required(fields, "category");
                if (!java.util.List.of("High Protein", "Low Calorie", "Keto", "My Recipes").contains(category))
                    throw new IllegalArgumentException("Choose a valid category");
                String difficulty = required(fields, "difficulty");
                if (!java.util.List.of("Easy", "Medium", "Hard").contains(difficulty))
                    throw new IllegalArgumentException("Choose a valid difficulty");
                synchronized (repository) {
                    int id = updating ? Integer.parseInt(path.substring(path.lastIndexOf('/') + 1)) : repository.nextId();
                    Recipe existing = updating ? repository.getRecipes().stream().filter(r -> r.getId() == id).findFirst().orElse(null) : null;
                    if (updating && existing == null) {
                        respond(exchange, 404, "{\"error\":\"Recipe not found\"}");
                        return;
                    }
                    Recipe recipe = new Recipe(id, name, category, difficulty,
                            number(fields, "prepTime"), number(fields, "calories"), number(fields, "protein"),
                            number(fields, "fat"), number(fields, "carbohydrates"), number(fields, "fiber"), updating ? existing.getImage() : "",
                            ingredients, instructions, required(fields, "mealType"));
                    recipe.withKnownNutrition(fields.keySet());

                    if (updating) recipe.withSuggestedId(existing.getSuggestedId());

                    if (updating) repository.updateRecipe(recipe);
                    else repository.addRecipe(recipe);
                    respond(exchange, updating ? 200 : 201, json(recipe));
                }
            } else {
                exchange.getResponseHeaders().set("Allow", "GET, POST");
                respond(exchange, 405, "{\"error\":\"Method not allowed\"}");
            }
        } else if (path.matches("/api/recipes/[0-9]+") && method.equals("DELETE")) {
            int recipeId = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
            boolean deleted = store.atomic(() -> RecipeCalendarService.deleteRecipe(repository, meals, recipeId));
            respond(exchange, deleted ? 200 : 404, deleted ? "{}" : "{\"error\":\"Recipe not found\"}");
        } else {
            respond(exchange, 404, "{\"error\":\"Not found\"}");
        }
    }

    // An omitted filter preserves the existing private-recipe collection.
    static String recipeFilter(String query) {
        String filter = null;
        if (query != null) {
            for (String pair : query.split("&")) {
                String[] parts = pair.split("=", 2);
                if (!URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals("filter")) continue;
                if (filter != null) throw new IllegalArgumentException("Supply filter only once");
                filter = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                if (!java.util.List.of("suggested", "saved", "all").contains(filter))
                    throw new IllegalArgumentException("filter must be suggested, saved, or all");
            }
        }
        return filter == null ? "saved" : filter;
    }

    static Map<String, String> form(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";")[0].trim().equalsIgnoreCase("application/x-www-form-urlencoded"))
            throw new ApiError(415, "Expected form-encoded fields.");
        byte[] body = exchange.getRequestBody().readNBytes(65537);
        if (body.length > 65536) throw new ApiError(413, "Request is too large.");
        Map<String, String> fields = new HashMap<>();
        for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            String[] parts = pair.split("=", 2);
            fields.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return fields;
    }
    private static String required(Map<String, String> fields, String key) {
        String value = fields.getOrDefault(key, "").trim();
        if (value.isEmpty() || value.length() > 10000) throw new IllegalArgumentException("Enter a valid " + key);
        return value;
    }

    private static int number(Map<String, String> fields, String key) {
        try {
            int value = Integer.parseInt(fields.getOrDefault(key, "0"));
            if (value < 0 || value > 100000) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a whole number between 0 and 100000");
        }
    }

    static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 32) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    private static String json(Recipe r) {
        return "{\"source\":\"saved\",\"id\":" + r.getId() + ",\"name\":" + quote(r.getName())
                + ",\"category\":" + quote(r.getCategory()) + ",\"difficulty\":" + quote(r.getDifficulty())
                + ",\"prepTime\":" + r.getPrepTime() + ",\"calories\":" + r.getCalories()
                + ",\"protein\":" + r.getProtein() + ",\"fat\":" + r.getFat()
                + ",\"carbohydrates\":" + r.getCarbohydrates() + ",\"fiber\":" + r.getFiber()
                + (r.getSuggestedId() == null ? "" : ",\"suggestedId\":" + quote(r.getSuggestedId()))
                + ",\"image\":" + quote(r.getImage()) + ",\"ingredients\":" + quote(r.getIngredients())
                + ",\"instructions\":" + quote(r.getInstructions()) + ",\"mealType\":" + quote(r.getMealType()) + "}";
    }

    static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
