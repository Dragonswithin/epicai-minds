package ai.epic.minds.runtime;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Immutable connection settings for the existing EpicAI-Minds PostgreSQL database.
 *
 * <p>The established {@code database.jdbc-url}, {@code username}, and {@code password}
 * keys remain valid. Parsing does not connect, create a database, reset data, or import
 * legacy NPC identities. A missing target fails startup rather than selecting volatile
 * memory. The URL names one host, optional port and database; query properties are
 * rejected so they cannot override the pool's credentials or blocking deadlines.
 * Credentials are deliberately omitted from the diagnostic representation.
 */
public record ActorMemoryDatabaseSettings(String jdbcUrl, String username, String password) {
    public ActorMemoryDatabaseSettings {
        Objects.requireNonNull(jdbcUrl, "database.jdbc-url");
        Objects.requireNonNull(username, "database.username");
        Objects.requireNonNull(password, "database.password");
        if (!jdbcUrl.startsWith("jdbc:postgresql://") || username.isBlank()) {
            throw new IllegalArgumentException("Configure a PostgreSQL database.jdbc-url and database.username.");
        }
        try {
            URI target = new URI(jdbcUrl.substring("jdbc:".length()));
            if (target.getHost() == null || target.getUserInfo() != null
                    || target.getPath() == null || target.getPath().length() <= 1
                    || target.getPath().substring(1).contains("/")
                    || target.getPort() == 0 || target.getPort() > 65535
                    || target.getQuery() != null || target.getFragment() != null) {
                throw new IllegalArgumentException("database.jdbc-url must name one PostgreSQL host and database without query properties.");
            }
        } catch (URISyntaxException failure) {
            throw new IllegalArgumentException("database.jdbc-url is not a valid PostgreSQL target.");
        }
    }

    /** Reads only the connection contract; old auto-create/reset options have no effect. */
    public static ActorMemoryDatabaseSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        return new ActorMemoryDatabaseSettings(
                text(config, "database.jdbc-url"), text(config, "database.username"),
                text(config, "database.password"));
    }

    private static String text(ConfigurationSection config, String key) {
        Object value = config.get(key);
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(key + " must be configured as text.");
        }
        return text;
    }

    @Override
    public String toString() {
        return "ActorMemoryDatabaseSettings[configured PostgreSQL target]";
    }
}
