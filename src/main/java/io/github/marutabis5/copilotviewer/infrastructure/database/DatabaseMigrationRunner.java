package io.github.marutabis5.copilotviewer.infrastructure.database;

import jakarta.annotation.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.jboss.logging.Logger;

import javax.sql.DataSource;

/**
 * Runs Flyway database migrations against the provisioned PostgreSQL DataSource
 * when the CDI application scope starts up.
 */
@ApplicationScoped
public class DatabaseMigrationRunner {

    private static final Logger LOG = Logger.getLogger(DatabaseMigrationRunner.class);

    @Resource(lookup = "java:jboss/datasources/PostgreSQLDS")
    DataSource dataSource;

    void onStart(@Observes @Initialized(ApplicationScoped.class) Object event) {
        LOG.info("Running Flyway database migrations...");
        MigrateResult result = Flyway.configure()
                .dataSource(dataSource)
                .load()
                .migrate();
        LOG.infof("Flyway migrations completed: applied=%d, targetSchemaVersion=%s",
                result.migrationsExecuted,
                result.targetSchemaVersion != null ? result.targetSchemaVersion : "none");
    }
}
