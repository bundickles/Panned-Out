import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** One account's snapshots. Share one instance per directory in a single server process. */
final class ShoppingListRepository {
    private final Path directory;
    private final PropertiesStore store;
    ShoppingListRepository(Path directory) { this(directory, new FilePropertiesStore()); }

    ShoppingListRepository(Path directory, PropertiesStore store) {
        this.directory = directory.toAbsolutePath().normalize();
        this.store = store;
    }

    synchronized SavedShoppingList save(SavedShoppingList snapshot) throws IOException {
        write(snapshot);
        return snapshot;
    }

    synchronized List<SavedShoppingList> getLists() throws IOException {
        List<Path> files = store.list(directory);
        List<SavedShoppingList> lists = new ArrayList<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            String id = name.substring(0, name.length() - ".properties".length());
            try { lists.add(get(SavedShoppingList.uuid(id))); }
            catch (IllegalArgumentException e) { throw new IOException("Invalid shopping list filename", e); }
        }
        return lists;
    }

    synchronized SavedShoppingList get(String id) throws IOException {
        Properties data;
        try {
            data = store.read(path(id));
        } catch (NoSuchFileException e) {
            throw new RecipeServer.ApiError(404, "Shopping list not found.");
        } catch (IllegalArgumentException e) { throw new IOException("Invalid shopping list storage", e); }
        try {
            if (!"1".equals(data.getProperty("version"))) throw new IllegalArgumentException("Invalid version");
            SavedShoppingList snapshot = SavedShoppingList.decode(data, true);
            if (!snapshot.id.equals(id)) throw new IllegalArgumentException("Mismatched list ID");
            return snapshot;
        } catch (IllegalArgumentException e) { throw new IOException("Invalid shopping list storage", e); }
    }

    synchronized SavedShoppingList setPurchased(String listId, String itemId, boolean purchased) throws IOException {
        SavedShoppingList updated = get(listId).withPurchased(SavedShoppingList.uuid(itemId), purchased);
        write(updated);
        return updated;
    }

    synchronized void delete(String id) throws IOException {
        if (!store.delete(path(id)))
            throw new RecipeServer.ApiError(404, "Shopping list not found.");
    }

    private Path path(String id) { return directory.resolve(SavedShoppingList.uuid(id) + ".properties"); }

    private void write(SavedShoppingList snapshot) throws IOException {
        Path target = path(snapshot.id);
        store.write(target, snapshot.encode(), "Private shopping list snapshot");
    }
}
