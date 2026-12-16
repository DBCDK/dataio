package dk.dbc.dataio.harvester.rr.v3.queue;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import jakarta.ejb.DependsOn;
import jakarta.ejb.Singleton;
import jakarta.ejb.Startup;
import jakarta.ejb.TransactionManagement;
import jakarta.ejb.TransactionManagementType;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;

import javax.sql.DataSource;

/**
 * Migrates the harvest queue tables of the harvester tasks database at startup, after the task
 * repository migrations.
 * <p>
 * The tables live in the public schema next to the task repository tables but have their own
 * Flyway history table, harvest_queue_version, so the task repository migrations neither see nor
 * validate them. Flyway only migrates a non-empty schema without its history table when baselining
 * is on. The baseline version is 0, so V1 still runs on a database where the task repository
 * tables already exist.
 * </p>
 * <p>
 * Transactions are bean-managed because Flyway commits on its connection itself, which a JTA
 * transaction does not allow.
 * </p>
 */
@Startup
@Singleton
@DependsOn("TaskRepoDatabaseMigrator")
@TransactionManagement(TransactionManagementType.BEAN)
public class HarvestQueueDatabaseMigrator {
    @Resource(lookup = "jdbc/dataio/harvester/tasks")
    DataSource dataSource;

    public HarvestQueueDatabaseMigrator() {
    }

    public HarvestQueueDatabaseMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Applies the pending harvest queue migrations.
     */
    @PostConstruct
    public void migrate() {
        FluentConfiguration config = Flyway.configure()
                .dataSource(dataSource)
                .table("harvest_queue_version")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .locations("classpath:dk/dbc/dataio/harvester/rr/v3/queue/db/migration");
        PostgreSQLConfigurationExtension configurationExtension = config.getPluginRegister()
                .getPlugin(PostgreSQLConfigurationExtension.class);
        configurationExtension.setTransactionalLock(false);
        config.load().migrate();
    }
}
