package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.webhookrelay.TestcontainersConfiguration;
import com.webhookrelay.source.SourceSecrets;

/** Drives a worker by hand, on real PostgreSQL. The scheduled one is turned off. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DeliveryWorkerTest {

	@Autowired
	DeliveryQueue queue;

	@Autowired
	JdbcClient jdbc;

	private final CountDownLatch requestArrived = new CountDownLatch(1);

	private final SourceSecrets secrets = mock();

	private HttpServer destination;

	private DeliveryWorker worker;

	@BeforeEach
	void start() throws Exception {
		emptyTheQueue();
		destination = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		destination.createContext("/", (exchange) -> {
			requestArrived.countDown();
			sleep(500);
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
		});
		destination.start();
		when(secrets.find(any())).thenReturn(Optional.of(new byte[32]));
		var sender = new WebhookSender(InetAddressFilter.externalAddresses().or("127.0.0.0/8"), Duration.ofSeconds(5));
		worker = new DeliveryWorker(queue, sender, secrets, Duration.ofSeconds(30));
	}

	@AfterEach
	void stop() {
		destination.stop(0);
		emptyTheQueue();
	}

	@Test
	void stoppingFinishesTheRunningDeliveryAndClaimsNoMore() throws Exception {
		insertDeliveries(2);
		jdbc.sql("""
				UPDATE delivery SET next_attempt_at = now() + interval '1 hour'
				WHERE id = (SELECT id FROM delivery LIMIT 1)
				""").update();
		worker.deliverDue();
		assertThat(requestArrived.await(5, TimeUnit.SECONDS)).isTrue();

		var started = Instant.now();
		worker.stop();
		assertThat(statuses()).containsExactly("PENDING", "SUCCEEDED");
		assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(5));

		jdbc.sql("UPDATE delivery SET next_attempt_at = now()").update();
		worker.deliverDue();
		assertThat(statuses()).containsExactly("PENDING", "SUCCEEDED");
	}

	@Test
	void anInternalErrorDoesNotUseUpAnAttempt() {
		insertDeliveries(1);
		jdbc.sql("UPDATE delivery SET attempt_count = 7").update(); // only the last attempt is left
		when(secrets.find(any())).thenThrow(new IllegalStateException("wrong encryption key"))
			.thenReturn(Optional.of(new byte[32]));

		deliverDueAndWaitFor("ABANDONED");
		assertThat(statuses()).containsExactly("PENDING");
		assertThat(requestArrived.getCount()).isEqualTo(1); // nothing was sent
		assertThat(jdbc.sql("""
				SELECT attempt_count = 7 AND next_attempt_at BETWEEN now() + interval '10 seconds'
				                                             AND now() + interval '30 seconds' FROM delivery
				""").query(Boolean.class).single()).isTrue();

		jdbc.sql("UPDATE delivery SET next_attempt_at = now()").update();
		deliverDueAndWaitFor("SUCCEEDED"); // the same attempt, now with the right key
		assertThat(statuses()).containsExactly("SUCCEEDED");
	}

	/** Expects the delivery to have only attempt 8. */
	private void deliverDueAndWaitFor(String outcome) {
		assertThatCode(worker::deliverDue).doesNotThrowAnyException();
		await().atMost(Duration.ofSeconds(5))
			.untilAsserted(
					() -> assertThat(jdbc.sql("SELECT attempt_no || ':' || outcome FROM delivery_attempt").query(String.class).list())
						.containsExactly("8:" + outcome));
	}

	private void insertDeliveries(int count) {
		jdbc.sql("""
				WITH s AS (INSERT INTO source (name, signing_secret) VALUES ('shop', '\\x01') RETURNING id),
				d AS (INSERT INTO destination (source_id, url) SELECT id, ? FROM s RETURNING id),
				e AS (INSERT INTO event (source_id, external_id, body)
				      SELECT s.id, 'evt_' || n, '{}' FROM s, generate_series(1, ?) n RETURNING id)
				INSERT INTO delivery (event_id, destination_id) SELECT e.id, d.id FROM e, d
				""").params("http://127.0.0.1:" + destination.getAddress().getPort() + "/hook", count).update();
	}

	private List<String> statuses() {
		return jdbc.sql("SELECT status FROM delivery ORDER BY status").query(String.class).list();
	}

	private void emptyTheQueue() {
		jdbc.sql("TRUNCATE source CASCADE").update();
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
