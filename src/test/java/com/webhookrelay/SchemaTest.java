package com.webhookrelay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/** The business rules PostgreSQL must enforce even if the Java code has a bug. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@Transactional
class SchemaTest {

	@Autowired
	JdbcClient jdbc;

	UUID source;

	UUID destination;

	UUID event;

	UUID delivery;

	@BeforeEach
	void insertOneDelivery() {
		source = insert("INSERT INTO source (name, signing_secret) VALUES ('shop', '\\x01') RETURNING id");
		destination = insert("INSERT INTO destination (source_id, signing_secret, url) VALUES (?, '\\x01', 'https://example.com') RETURNING id",
				source);
		event = insertEvent("evt_1");
		delivery = insert("INSERT INTO delivery (source_id, event_id, destination_id) VALUES (?, ?, ?) RETURNING id",
						source, event,
				destination);
	}

	@Test
	void newDeliveryIsPendingAndDueNow() {
		assertThat(jdbc.sql("""
				SELECT count(*) FROM delivery
				WHERE status = 'PENDING' AND run = 1 AND attempt_count = 0 AND next_attempt_at <= now()
				""").query(Long.class).single()).isEqualTo(1);
	}

	@Test
	void eventIdIsUniquePerSource() {
		assertRejected("event_source_id_external_id_key", () -> insertEvent("evt_1"));
	}

	@Test
	void sameEventIdIsAllowedFromAnotherSource() {
		source = insert("INSERT INTO source (name, signing_secret) VALUES ('other', '\\x01') RETURNING id");
		assertThat(insertEvent("evt_1")).isNotNull();
	}

	@Test
	void eventHasOneDeliveryPerDestination() {
		assertRejected("delivery_event_id_destination_id_key",
				() -> insert("INSERT INTO delivery (source_id, event_id, destination_id) VALUES (?, ?, ?) RETURNING id",
						source, event,
						destination));
	}

	@Test
	void aDeliveryCannotLeadToAnotherSourcesDestination() {
		UUID other = insert("INSERT INTO source (name, signing_secret) VALUES ('other', '\\x01') RETURNING id");
		UUID foreign = insert("INSERT INTO destination (source_id, signing_secret, url) VALUES (?, '\\x01', 'https://example.com') RETURNING id",
				other);
		String sql = "INSERT INTO delivery (source_id, event_id, destination_id) VALUES (?, ?, ?) RETURNING id";
		assertRejected("delivery_destination_fkey", () -> insert(sql, source, event, foreign));
	}

	@Test
	void aDeliveryCannotClaimAnotherSourcesEvent() {
		UUID other = insert("INSERT INTO source (name, signing_secret) VALUES ('other', '\\x01') RETURNING id");
		UUID foreign = insert("INSERT INTO destination (source_id, signing_secret, url) VALUES (?, '\\x01', 'https://example.com') RETURNING id",
				other);
		String sql = "INSERT INTO delivery (source_id, event_id, destination_id) VALUES (?, ?, ?) RETURNING id";
		assertRejected("delivery_event_fkey", () -> insert(sql, other, event, foreign));
	}

	@Test
	void destinationMustBeHttp() {
		assertRejected("destination_url_check",
				() -> insert("INSERT INTO destination (source_id, signing_secret, url) VALUES (?, '\\x01', 'file:///etc/passwd') RETURNING id",
						source));
	}

	@Test
	void ninthAttemptIsImpossible() {
		assertRejected("delivery_attempt_count_check", () -> update("attempt_count = 9"));
	}

	@Test
	void unknownStatusIsRejected() {
		assertRejected("delivery_status_check", () -> update("status = 'LOST'"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "status = 'IN_PROGRESS'", // in progress without a lease
			"status = 'IN_PROGRESS', lease_token = gen_random_uuid()", // lease that never expires
			"lease_token = gen_random_uuid(), lease_until = now()" }) // pending but leased
	void leaseExistsExactlyWhileInProgress(String change) {
		assertRejected("delivery_lease_check", () -> update(change));
	}

	@Test
	void attemptNumberIsUniqueWithinARun() {
		insertAttempt(1, "IN_PROGRESS", null);
		assertRejected("delivery_attempt_delivery_id_run_attempt_no_key", () -> insertAttempt(1, "IN_PROGRESS", null));
	}

	@Test
	void finishedAttemptNeedsAFinishTime() {
		assertRejected("delivery_attempt_finished_check", () -> insertAttempt(1, "FAILED", null));
	}

	private UUID insertEvent(String externalId) {
		return insert("INSERT INTO event (source_id, external_id, body) VALUES (?, ?, '\\x7b7d') RETURNING id", source,
				externalId);
	}

	private void insertAttempt(int number, String outcome, java.time.OffsetDateTime finishedAt) {
		jdbc.sql("INSERT INTO delivery_attempt (delivery_id, run, attempt_no, outcome, finished_at) VALUES (?, 1, ?, ?, ?)")
			.params(delivery, number, outcome, finishedAt)
			.update();
	}

	private void update(String change) {
		jdbc.sql("UPDATE delivery SET " + change + " WHERE id = ?").param(delivery).update();
	}

	private UUID insert(String sql, Object... params) {
		return jdbc.sql(sql).params(params).query(UUID.class).single();
	}

	private static void assertRejected(String constraint, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).hasMessageContaining(constraint);
	}

}
