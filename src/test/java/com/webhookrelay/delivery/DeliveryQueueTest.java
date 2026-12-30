package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.webhookrelay.TestcontainersConfiguration;

/** The queue rules, tested on real PostgreSQL with the background worker turned off. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DeliveryQueueTest {

	@Autowired
	DeliveryQueue queue;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactions;

	/** Also afterwards, because other test classes can share this database. */
	@BeforeEach
	@AfterEach
	void emptyTheQueue() {
		jdbc.sql("TRUNCATE source CASCADE").update();
	}

	@Test
	void eightWorkersNeverClaimTheSameDelivery() throws Exception {
		insertDeliveries(400);
		var start = new CountDownLatch(1);
		List<Future<List<UUID>>> workers = new ArrayList<>();
		try (var executor = Executors.newFixedThreadPool(8)) {
			for (int i = 0; i < 8; i++) {
				workers.add(executor.submit(() -> {
					start.await();
					List<UUID> claimed = new ArrayList<>();
					Optional<ClaimedDelivery> next;
					while ((next = queue.claim(Set.of())).isPresent()) {
						claimed.add(next.get().id());
					}
					return claimed;
				}));
			}
			start.countDown();
		}
		List<UUID> all = new ArrayList<>();
		for (var worker : workers) {
			all.addAll(worker.get());
		}
		assertThat(all).hasSize(400).doesNotHaveDuplicates();
	}

	@Test
	void aSecondWorkerSkipsALockedDeliveryInsteadOfWaiting() {
		insertDeliveries(1);
		new TransactionTemplate(transactions).executeWithoutResult((tx) -> {
			assertThat(queue.claim(Set.of())).isPresent(); // not committed yet, so the row is still locked
			var other = CompletableFuture.supplyAsync(() -> queue.claim(Set.of())).orTimeout(5, TimeUnit.SECONDS).join();
			assertThat(other).isEmpty();
		});
	}

	@Test
	void claimCarriesEverythingNeededToSend() {
		insertDeliveries(1);
		var delivery = queue.claim(Set.of()).orElseThrow();
		assertThat(delivery.attemptCount()).isEqualTo(1);
		assertThat(delivery.url()).isEqualTo("https://example.com/hook");
		assertThat(delivery.externalId()).isEqualTo("evt_1");
		assertThat(delivery.contentType()).isEqualTo("application/json");
		assertThat(delivery.body()).isEqualTo("{}".getBytes());
		assertThat(attempts()).containsExactly("1:IN_PROGRESS");
	}

	@Test
	void aDisabledDestinationIsPausedUntilItIsEnabledAgain() {
		insertDeliveries(1);
		jdbc.sql("UPDATE destination SET enabled = false").update();
		assertThat(queue.claim(Set.of())).isEmpty();
		assertThat(status()).isEqualTo("PENDING");

		jdbc.sql("UPDATE destination SET enabled = true").update();
		assertThat(queue.claim(Set.of())).isPresent();
	}

	@Test
	void theLongestDueDeliveryOfADestinationThatIsNotSkippedComesFirst() {
		insertDeliveries(1);
		// A second destination of the same event, due earlier.
		jdbc.sql("""
				WITH d AS (INSERT INTO destination (source_id, signing_secret, url) SELECT id, '\\x01', 'https://example.com/older' FROM source
				           RETURNING id)
				INSERT INTO delivery (source_id, event_id, destination_id, next_attempt_at)
				SELECT e.source_id, e.id, d.id, now() - interval '1 minute' FROM event e, d
				""").update();
		var older = jdbc.sql("SELECT id FROM destination WHERE url LIKE '%/older'").query(UUID.class).single();
		var skipping = queue.claim(Set.of(older)).orElseThrow();
		assertThat(skipping.url()).isEqualTo("https://example.com/hook");
		assertThat(queue.claim(Set.of(older))).isEmpty();
		queue.fail(skipping, 500, "HTTP 500", Duration.ZERO);
		assertThat(queue.claim(Set.of()).orElseThrow().destinationId()).isEqualTo(older);
	}

	@Test
	void successIsFinal() {
		insertDeliveries(1);
		assertThat(queue.succeed(queue.claim(Set.of()).orElseThrow(), 204)).isTrue();
		assertThat(status()).isEqualTo("SUCCEEDED");
		assertThat(attempts()).containsExactly("1:SUCCEEDED");
		assertThat(queue.claim(Set.of())).isEmpty();
	}

	@Test
	void failureWaitsBeforeTheNextAttempt() {
		insertDeliveries(1);
		assertThat(queue.fail(queue.claim(Set.of()).orElseThrow(), 500, "HTTP 500", Duration.ofMinutes(1))).isTrue();
		assertThat(status()).isEqualTo("PENDING");
		assertThat(queue.claim(Set.of())).isEmpty();

		jdbc.sql("UPDATE delivery SET next_attempt_at = next_attempt_at - interval '61 seconds'").update();
		assertThat(queue.claim(Set.of()).orElseThrow().attemptCount()).isEqualTo(2);
		assertThat(attempts()).containsExactly("1:FAILED", "2:IN_PROGRESS");
	}

	@Test
	void eighthFailureMovesTheDeliveryToTheDeadLetterList() {
		insertDeliveries(1);
		for (int i = 1; i <= 8; i++) {
			assertThat(status()).isEqualTo("PENDING");
			queue.fail(queue.claim(Set.of()).orElseThrow(), null, "timeout", Duration.ZERO);
		}
		assertThat(status()).isEqualTo("DEAD");
		assertThat(queue.claim(Set.of())).isEmpty();
		assertThat(attempts()).hasSize(8);
	}

	/** Otherwise a slow delivery would be taken for a crashed one. Saving can wait 30 s for a database connection. */
	@Test
	void leaseOutlastsSendingAndSaving() {
		assertThat(DeliveryQueue.LEASE).isGreaterThan(WebhookSender.TIME_LIMIT.plusSeconds(30));
	}

	@Test
	void aRunningDeliveryIsNotRecovered() {
		insertDeliveries(1);
		queue.claim(Set.of());
		assertThat(queue.recoverExpired()).isZero();
		assertThat(status()).isEqualTo("IN_PROGRESS");
	}

	@Test
	void aCrashedWorkersDeliveryIsRecoveredAndItsLateResultIsIgnored() {
		insertDeliveries(1);
		var crashed = queue.claim(Set.of()).orElseThrow();
		expireLease();
		assertThat(queue.recoverExpired()).isEqualTo(1);
		var recovered = queue.claim(Set.of()).orElseThrow();
		assertThat(recovered.id()).isEqualTo(crashed.id());

		assertThat(queue.succeed(crashed, 200)).isFalse();
		assertThat(queue.fail(crashed, 500, "late", Duration.ZERO)).isFalse();
		assertThat(queue.release(crashed, "late", Duration.ZERO)).isFalse();
		assertThat(status()).isEqualTo("IN_PROGRESS");
		assertThat(attempts()).containsExactly("1:ABANDONED", "2:IN_PROGRESS");
		assertThat(queue.succeed(recovered, 200)).isTrue();
	}

	@Test
	void aCrashOnTheLastAttemptEndsInTheDeadLetterList() {
		insertDeliveries(1);
		jdbc.sql("UPDATE delivery SET attempt_count = 7").update();
		queue.claim(Set.of());
		expireLease();
		queue.recoverExpired();
		assertThat(status()).isEqualTo("DEAD");
		assertThat(attempts()).containsExactly("8:ABANDONED");
	}

	private void insertDeliveries(int count) {
		jdbc.sql("""
				WITH s AS (INSERT INTO source (name, signing_secret) VALUES ('shop', '\\x01') RETURNING id),
				d AS (INSERT INTO destination (source_id, signing_secret, url) SELECT id, '\\x01', 'https://example.com/hook' FROM s RETURNING id),
				e AS (INSERT INTO event (source_id, external_id, content_type, body)
				      SELECT s.id, 'evt_' || n, 'application/json', '{}' FROM s, generate_series(1, ?) n RETURNING id)
				INSERT INTO delivery (source_id, event_id, destination_id) SELECT s.id, e.id, d.id FROM s, e, d
				""").param(count).update();
	}

	private void expireLease() {
		jdbc.sql("UPDATE delivery SET lease_until = now() - interval '1 second'").update();
	}

	private String status() {
		return jdbc.sql("SELECT status FROM delivery").query(String.class).single();
	}

	private List<String> attempts() {
		return jdbc.sql("SELECT attempt_no || ':' || outcome FROM delivery_attempt ORDER BY attempt_no")
			.query(String.class)
			.list();
	}

}
