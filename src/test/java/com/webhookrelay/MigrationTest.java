package com.webhookrelay;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Upgrades a database that already contains data, in its own schema. The other tests start from an empty one. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class MigrationTest {

	@Autowired
	DataSource dataSource;

	@Autowired
	JdbcClient jdbc;

	@AfterEach
	void dropSchema() {
		jdbc.sql("DROP SCHEMA IF EXISTS upgrade CASCADE").update();
	}

	@Test
	void existingDeliveriesKeepTheirSourceAndDestinationsTheirSecret() {
		migrateTo("3");
		jdbc.sql("INSERT INTO upgrade.source (name, signing_secret) VALUES ('shop', '\\x01'), ('other', '\\x02')").update();
		jdbc.sql("INSERT INTO upgrade.destination (source_id, url) SELECT id, 'https://example.com' FROM upgrade.source")
			.update();
		jdbc.sql("INSERT INTO upgrade.event (source_id, external_id, body) SELECT id, 'evt_1', '{}' FROM upgrade.source")
			.update();
		jdbc.sql("""
				INSERT INTO upgrade.delivery (event_id, destination_id)
				SELECT e.id, d.id FROM upgrade.event e JOIN upgrade.destination d USING (source_id)
				""").update();

		migrateTo("latest");

		assertThat(jdbc.sql("""
				SELECT count(*) FROM upgrade.delivery d JOIN upgrade.event e ON e.id = d.event_id
				WHERE d.source_id = e.source_id
				""").query(Long.class).single()).isEqualTo(2);
		// Receivers set up before destinations had their own secret must still accept our signatures.
		assertThat(jdbc.sql("""
				SELECT count(*) FROM upgrade.destination d JOIN upgrade.source s ON s.id = d.source_id
				WHERE d.signing_secret = s.signing_secret
				""").query(Long.class).single()).isEqualTo(2);
	}

	private void migrateTo(String version) {
		Flyway.configure().dataSource(dataSource).schemas("upgrade").target(version).load().migrate();
	}

}
