package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.webhookrelay.TestcontainersConfiguration;
import com.webhookrelay.source.SourceSecrets;

/** Drives a worker by hand, on real PostgreSQL. The scheduled one is turned off. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class DeliveryWorkerTest {

	private static final String DEAD_LETTER = "Delivery is now a dead letter";

	@Autowired
	DeliveryQueue queue;

	@Autowired
	JdbcClient jdbc;

	private final CountDownLatch requestArrived = new CountDownLatch(1);

	private final SourceSecrets secrets = mock();

	private final CountDownLatch testFinished = new CountDownLatch(1);

	private final AtomicInteger hangingRequests = new AtomicInteger();

	private final AtomicInteger atOnce = new AtomicInteger();

	private final AtomicInteger mostAtOnce = new AtomicInteger();

	private HttpServer destination;

	private WebhookSender sender;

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
		destination.createContext("/hanging", (exchange) -> {
			hangingRequests.incrementAndGet();
			await(testFinished);
			exchange.close();
		});
		destination.createContext("/fast", (exchange) -> {
			mostAtOnce.accumulateAndGet(atOnce.incrementAndGet(), Math::max);
			sleep(50);
			atOnce.decrementAndGet();
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
		});
		destination.createContext("/broken", (exchange) -> {
			exchange.sendResponseHeaders(500, -1);
			exchange.close();
		});
		destination.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		destination.start();
		when(secrets.findForDestination(any())).thenReturn(Optional.of(new byte[32]));
		sender = new WebhookSender(InetAddressFilter.externalAddresses().or("127.0.0.0/8"), Duration.ofSeconds(5));
		worker = new DeliveryWorker(queue, sender, secrets, Duration.ofSeconds(30));
	}

	@AfterEach
	void stop() throws Exception {
		testFinished.countDown();
		worker.stop();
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
	void aDeliveryClaimedWhileStoppingIsStillSent() throws Exception {
		insertDeliveries(1);
		var claimed = new CountDownLatch(1);
		var stopStarted = new CountDownLatch(1);
		var slowQueue = spy(queue);
		doAnswer((call) -> {
			var delivery = call.callRealMethod();
			claimed.countDown();
			await(stopStarted);
			return delivery;
		}).when(slowQueue).claim(any());
		worker = new DeliveryWorker(slowQueue, sender, secrets, Duration.ofSeconds(30));
		startInBackground();
		assertThat(claimed.await(5, TimeUnit.SECONDS)).isTrue();

		var stopping = Thread.startVirtualThread(() -> {
			try {
				worker.stop();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		});
		sleep(300); // time for stop() to get as far as it can
		stopStarted.countDown();
		assertThat(stopping.join(Duration.ofSeconds(10))).isTrue();
		assertThat(statuses()).containsExactly("SUCCEEDED");
	}

	@Test
	void anInternalErrorDoesNotUseUpAnAttempt() {
		insertDeliveries(1);
		jdbc.sql("UPDATE delivery SET attempt_count = 7").update(); // only the last attempt is left
		when(secrets.findForDestination(any())).thenThrow(new IllegalStateException("wrong encryption key"))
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

	@Test
	void aHangingDestinationDoesNotBlockTheOthers() {
		insertDeliveries("/hanging", 12);
		insertDeliveries("/fast", 1); // due last, so it is behind the whole backlog
		startInBackground();
		Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(statuses()).contains("SUCCEEDED"));
		assertThat(hangingRequests).hasValue(3);
	}

	@Test
	void theLimitKeepsAFastDestinationBusyWithoutWaitingForTheNextPoll() {
		insertDeliveries("/fast", 30);
		startInBackground();
		// Three per one-second poll would take about 10 seconds.
		Awaitility.await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> assertThat(statuses()).containsOnly("SUCCEEDED"));
		assertThat(mostAtOnce).hasValue(3);
	}

	@Test
	void onlyTheLastFailedAttemptIsLoggedAsADeadLetter(CapturedOutput output) throws Exception {
		insertDeliveries("/broken", 1);
		jdbc.sql("UPDATE delivery SET attempt_count = 6").update();
		worker.deliverDue();
		Awaitility.await().untilAsserted(() -> assertThat(statuses()).containsExactly("PENDING"));
		assertThat(output).doesNotContain(DEAD_LETTER);

		jdbc.sql("UPDATE delivery SET next_attempt_at = now()").update();
		worker.deliverDue();
		Awaitility.await().untilAsserted(() -> assertThat(output).contains(DEAD_LETTER, deliveryId(), "evt_1"));
		assertThat(statuses()).containsExactly("DEAD");
	}

	@Test
	void aCrashOnTheLastAttemptIsLoggedAsADeadLetter(CapturedOutput output) {
		insertDeliveries(1);
		jdbc.sql("UPDATE delivery SET attempt_count = 7").update();
		queue.claim(Set.of()).orElseThrow();
		jdbc.sql("UPDATE delivery SET lease_until = now() - interval '1 second'").update();
		worker.recoverAbandoned();
		assertThat(statuses()).containsExactly("DEAD");
		assertThat(output).contains(DEAD_LETTER, deliveryId(), "evt_1");
	}

	private String deliveryId() {
		return jdbc.sql("SELECT id FROM delivery").query(String.class).single();
	}

	private void startInBackground() {
		Thread.startVirtualThread(() -> {
			try {
				worker.deliverDue();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		});
	}

	/** Expects the delivery to have only attempt 8. */
	private void deliverDueAndWaitFor(String outcome) {
		assertThatCode(worker::deliverDue).doesNotThrowAnyException();
		Awaitility.await().atMost(Duration.ofSeconds(5))
			.untilAsserted(
					() -> assertThat(jdbc.sql("SELECT attempt_no || ':' || outcome FROM delivery_attempt").query(String.class).list())
						.containsExactly("8:" + outcome));
	}

	private void insertDeliveries(int count) {
		insertDeliveries("/hook", count);
	}

	private void insertDeliveries(String path, int count) {
		jdbc.sql("""
				WITH s AS (INSERT INTO source (name, signing_secret) VALUES (?, '\\x01') RETURNING id),
				d AS (INSERT INTO destination (source_id, signing_secret, url) SELECT id, '\\x01', ? FROM s RETURNING id),
				e AS (INSERT INTO event (source_id, external_id, body)
				      SELECT s.id, 'evt_' || n, '{}' FROM s, generate_series(1, ?) n RETURNING id)
				INSERT INTO delivery (source_id, event_id, destination_id) SELECT s.id, e.id, d.id FROM s, e, d
				""").params(path, "http://127.0.0.1:" + destination.getAddress().getPort() + path, count).update();
	}

	private List<String> statuses() {
		return jdbc.sql("SELECT status FROM delivery ORDER BY status").query(String.class).list();
	}

	private void emptyTheQueue() {
		jdbc.sql("TRUNCATE source CASCADE").update();
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(20, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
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
