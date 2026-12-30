package com.webhookrelay.delivery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntUnaryOperator;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.webhookrelay.TestcontainersConfiguration;
import com.webhookrelay.event.WebhookSignature;

/** The whole path: signed event in, background worker, request out to a real local server. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "relay.worker.enabled=true", "relay.worker.poll-interval=20ms", "relay.retry-base-delay=1ms",
				"relay.allowed-private-addresses=127.0.0.0/8" })
@Import(TestcontainersConfiguration.class)
class DeliveryTest {

	private static final HttpClient http = HttpClient.newHttpClient();

	private static final String ADMIN = "Basic "
			+ Base64.getEncoder().encodeToString("admin:test-only-password".getBytes(UTF_8));

	@LocalServerPort
	int port;

	@Autowired
	JdbcClient jdbc;

	private final List<String> received = new CopyOnWriteArrayList<>();

	private final List<String> contentHeaders = new CopyOnWriteArrayList<>();

	private final List<Boolean> validSignatures = new CopyOnWriteArrayList<>();

	private HttpServer destination;

	private volatile byte[] key;

	private String eventId;

	@AfterEach
	void stopDestination() {
		destination.stop(0);
	}

	@Test
	void aDestinationThatFailsTwiceAndRecoversReceivesTheEvent() throws Exception {
		sendEventTo((request) -> (request <= 2) ? 500 : 200);
		awaitStatus("SUCCEEDED");
		assertThat(received).containsExactly("evt_1:hello", "evt_1:hello", "evt_1:hello");
		assertThat(validSignatures).containsExactly(true, true, true);
		assertThat(attempts()).containsExactly("1:FAILED:500", "2:FAILED:500", "3:SUCCEEDED:200");
	}

	@Test
	void aDestinationThatNeverRecoversGetsEightAttemptsThenDeadLetter() throws Exception {
		sendEventTo((request) -> 503);
		awaitStatus("DEAD");
		assertThat(received).hasSize(8);
		assertThat(attempts()).hasSize(8).allMatch((attempt) -> attempt.endsWith(":FAILED:503"));
	}

	@Test
	void aDeadDeliveryCanBeReplayedOnceTheDestinationIsFixed() throws Exception {
		sendEventTo((request) -> (request <= 8) ? 503 : 200);
		awaitStatus("DEAD");
		String id = jdbc.sql("SELECT id FROM delivery WHERE event_id = ?::uuid").param(eventId).query(String.class).single();
		var replay = http.send(HttpRequest.newBuilder(uri("/api/deliveries/" + id + "/replay"))
			.header("authorization", ADMIN)
			.POST(HttpRequest.BodyPublishers.noBody())
			.build(), BodyHandlers.ofString());
		assertThat(replay.statusCode()).isEqualTo(202);
		awaitStatus("SUCCEEDED");
		assertThat(received).hasSize(9);
		assertThat(attempts()).hasSize(9).contains("1:SUCCEEDED:200");
	}

	/** The body is passed on as it came, so without this header the receiver could not unpack it. */
	@Test
	void contentTypeAndEncodingArePassedOn() throws Exception {
		sendEventTo((request) -> 200, "content-type", "application/json", "content-encoding", "gzip");
		awaitStatus("SUCCEEDED");
		assertThat(contentHeaders).containsExactly("application/json:gzip");
	}

	@Test
	void aDeliveryLeftBehindByACrashedWorkerIsSentAgain() throws Exception {
		sendEventTo((request) -> 200);
		awaitStatus("SUCCEEDED");
		// Rewind to how a crash leaves it: sent, but the result never saved, and the lease has run out.
		jdbc.sql("""
				WITH a AS (UPDATE delivery_attempt SET outcome = 'IN_PROGRESS', http_status = NULL, finished_at = NULL
				           WHERE delivery_id = (SELECT id FROM delivery WHERE event_id = :event::uuid))
				UPDATE delivery SET status = 'IN_PROGRESS', lease_token = gen_random_uuid(),
				                    lease_until = now() - interval '1 second'
				WHERE event_id = :event::uuid
				""").param("event", eventId).update();
		awaitStatus("SUCCEEDED");
		assertThat(received).hasSize(2);
	}

	private void sendEventTo(IntUnaryOperator statusForRequest, String... extraHeaders) throws Exception {
		destination = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		destination.createContext("/", (exchange) -> {
			var headers = exchange.getRequestHeaders();
			String webhookId = headers.getFirst("webhook-id");
			byte[] body = exchange.getRequestBody().readAllBytes();
			validSignatures.add(WebhookSignature
				.sign(key, webhookId, Long.parseLong(headers.getFirst("webhook-timestamp")), body)
				.equals(headers.getFirst("webhook-signature")));
			contentHeaders.add(headers.getFirst("content-type") + ":" + headers.getFirst("content-encoding"));
			received.add(webhookId + ":" + new String(body, UTF_8));
			exchange.sendResponseHeaders(statusForRequest.applyAsInt(received.size()), -1);
			exchange.close();
		});
		destination.start();

		String source = api("/api/sources", "{\"name\": \"" + UUID.randomUUID() + "\"}");
		String id = JsonPath.read(source, "$.id");
		byte[] sourceKey = keyOf(source);
		key = keyOf(api("/api/sources/" + id + "/destinations",
				"{\"url\": \"http://127.0.0.1:" + destination.getAddress().getPort() + "/hook\"}"));

		long now = Instant.now().getEpochSecond();
		var request = HttpRequest.newBuilder(uri("/ingest/" + id));
		if (extraHeaders.length > 0) {
			request.headers(extraHeaders);
		}
		var response = http.send(request
			.header("webhook-id", "evt_1")
			.header("webhook-timestamp", "" + now)
			.header("webhook-signature", WebhookSignature.sign(sourceKey, "evt_1", now, "hello".getBytes(UTF_8)))
			.POST(HttpRequest.BodyPublishers.ofString("hello"))
			.build(), BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(202);
		eventId = JsonPath.read(response.body(), "$.eventId");
	}

	private static byte[] keyOf(String created) {
		return Base64.getDecoder()
			.decode(JsonPath.<String>read(created, "$.signingSecret").substring("whsec_".length()));
	}

	private void awaitStatus(String status) {
		await().atMost(Duration.ofSeconds(20))
			.untilAsserted(() -> assertThat(jdbc.sql("SELECT status FROM delivery WHERE event_id = ?::uuid")
				.param(eventId)
				.query(String.class)
				.single()).isEqualTo(status));
	}

	private List<String> attempts() {
		return jdbc.sql("""
				SELECT attempt_no || ':' || outcome || ':' || http_status FROM delivery_attempt a
				JOIN delivery d ON d.id = a.delivery_id WHERE d.event_id = ?::uuid ORDER BY attempt_no
				""").param(eventId).query(String.class).list();
	}

	private String api(String path, String json) throws Exception {
		var response = http.send(HttpRequest.newBuilder(uri(path))
			.header("authorization", ADMIN)
			.header("content-type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
		return response.body();
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + port + path);
	}

}
