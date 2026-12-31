package com.webhookrelay.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.webhookrelay.TestcontainersConfiguration;
import com.webhookrelay.settings.InvalidSettingException;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EventCleanupTest {

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactions;

	@BeforeEach
	void createSourceWithTwoDestinations() {
		emptyDatabase();
		jdbc.sql("INSERT INTO source (name, signing_secret) VALUES ('shop', '\\x01')").update();
		jdbc.sql("""
				INSERT INTO destination (source_id, signing_secret, url)
				SELECT id, '\\x01', 'https://example.com/' || n FROM source, generate_series(1, 2) n
				""").update();
	}

	@AfterEach
	void emptyDatabase() {
		jdbc.sql("TRUNCATE source CASCADE").update();
	}

	@Test
	void onlyOldEventsWithNothingLeftToDoAreDeleted() {
		insertEvent("old-delivered", 31, "SUCCEEDED", "SUCCEEDED");
		insertEvent("old-without-destination", 31);
		insertEvent("recent-delivered", 29, "SUCCEEDED");
		insertEvent("old-waiting", 31, "PENDING");
		insertEvent("old-sending", 31, "IN_PROGRESS");
		insertEvent("old-dead", 31, "DEAD");
		insertEvent("old-half-dead", 31, "SUCCEEDED", "DEAD");

		new EventCleanup(jdbc, "30").deleteOld();

		assertThat(events()).containsExactlyInAnyOrder("recent-delivered", "old-waiting", "old-sending", "old-dead",
				"old-half-dead");
		assertThat(count("delivery")).isEqualTo(6);
		assertThat(count("delivery_attempt")).isEqualTo(6);
	}

	@Test
	void nothingIsDeletedByDefault() {
		insertEvent("ancient", 5000, "SUCCEEDED");
		new EventCleanup(jdbc, "").deleteOld();
		assertThat(events()).containsExactly("ancient");
	}

	@Test
	void aLargeBacklogIsDeletedInOneRun() {
		jdbc.sql("""
				INSERT INTO event (source_id, external_id, body, received_at)
				SELECT id, 'evt_' || n, '{}', now() - interval '31 days' FROM source, generate_series(1, 1200) n
				""").update();
		new EventCleanup(jdbc, "30").deleteOld();
		assertThat(events()).isEmpty();
	}

	@Test
	void aDeliveryReplayedDuringTheCleanupIsKept() {
		insertEvent("old-delivered", 31, "SUCCEEDED");
		CompletableFuture<Void> cleanup = new TransactionTemplate(transactions).execute((tx) -> {
			jdbc.sql("UPDATE delivery SET status = 'PENDING', run = 2, attempt_count = 0").update();
			var running = CompletableFuture.runAsync(() -> new EventCleanup(jdbc, "30").deleteOld());
			Awaitility.await().until(this::aStatementWaitsForALock);
			return running;
		});
		// The whole batch is undone, and the next run starts with fresh data.
		assertThatThrownBy(() -> cleanup.get(5, TimeUnit.SECONDS))
			.hasCauseInstanceOf(DataIntegrityViolationException.class);
		assertThat(events()).containsExactly("old-delivered");
		assertThat(count("delivery_attempt")).isEqualTo(1);
	}

	@ParameterizedTest
	@ValueSource(strings = { "0", "6", "-30", "thirty", "7.5", "99999999999" })
	void unsafeSettingStopsStartup(String days) {
		assertThatExceptionOfType(InvalidSettingException.class).isThrownBy(() -> new EventCleanup(jdbc, days))
			.withMessageContaining("RELAY_RETENTION_DAYS");
	}

	@Test
	void sevenDaysIsTheShortestSetting() {
		assertThatCode(() -> new EventCleanup(jdbc, "7")).doesNotThrowAnyException();
	}

	private void insertEvent(String externalId, int ageInDays, String... statuses) {
		jdbc.sql("""
				INSERT INTO event (source_id, external_id, body, received_at)
				SELECT id, ?, '{}', now() - ? * interval '1 day' FROM source
				""").params(externalId, ageInDays).update();
		for (int i = 0; i < statuses.length; i++) {
			jdbc.sql("""
					WITH d AS (
					    INSERT INTO delivery (source_id, event_id, destination_id, status, attempt_count, lease_token, lease_until)
					    SELECT e.source_id, e.id, dest.id, :status, 1,
					           CASE WHEN :status = 'IN_PROGRESS' THEN gen_random_uuid() END,
					           CASE WHEN :status = 'IN_PROGRESS' THEN now() + interval '1 minute' END
					    FROM event e JOIN destination dest ON dest.url LIKE '%/' || :number
					    WHERE e.external_id = :event RETURNING id)
					INSERT INTO delivery_attempt (delivery_id, run, attempt_no) SELECT id, 1, 1 FROM d
					""").param("status", statuses[i]).param("number", "" + (i + 1)).param("event", externalId).update();
		}
	}

	private boolean aStatementWaitsForALock() {
		return jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
			.query(Long.class)
			.single() > 0;
	}

	private List<String> events() {
		return jdbc.sql("SELECT external_id FROM event").query(String.class).list();
	}

	private long count(String table) {
		return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
	}

}
