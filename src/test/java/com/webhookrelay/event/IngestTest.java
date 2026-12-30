package com.webhookrelay.event;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.webhookrelay.TestcontainersConfiguration;

/** Sends real HTTP requests to a real server, backed by real PostgreSQL. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class IngestTest {

	private static final byte[] BODY = "{ \"order\":  42, \"name\": \"বই\" }".getBytes(UTF_8);

	private static final HttpClient http = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

	@Autowired
	JdbcClient jdbc;

	String source;

	byte[] key;

	@BeforeEach
	void createSource() throws Exception {
		var created = api("/api/sources", "{\"name\": \"" + UUID.randomUUID() + "\"}");
		source = JsonPath.read(created.body(), "$.id");
		String secret = JsonPath.read(created.body(), "$.signingSecret");
		key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
	}

	@Test
	void validEventIsStoredExactlyWithOneDeliveryPerEnabledDestination() throws Exception {
		addDestination("https://93.184.215.14/a");
		addDestination("https://93.184.215.14/b");
		addDestination("https://93.184.215.14/off");
		jdbc.sql("UPDATE destination SET enabled = false WHERE source_id = ?::uuid AND url LIKE '%/off'")
			.param(source)
			.update();

		var response = send("evt_1", BODY);

		assertThat(response.statusCode()).isEqualTo(202);
		assertThat((Boolean) JsonPath.read(response.body(), "$.duplicate")).isFalse();
		assertThat(jdbc.sql("SELECT body FROM event WHERE source_id = ?::uuid").param(source).query(byte[].class).single())
			.isEqualTo(BODY);
		assertThat(deliveries()).isEqualTo(2);
	}

	@Test
	void sameEventSent50TimesAtOnceIsStoredOnce() throws Exception {
		addDestination("https://93.184.215.14/a");
		var request = request("evt_1", Instant.now().getEpochSecond(), BODY);
		var start = new CountDownLatch(1);
		List<Future<HttpResponse<String>>> results = new ArrayList<>();
		try (var executor = Executors.newFixedThreadPool(50)) {
			for (int i = 0; i < 50; i++) {
				results.add(executor.submit(() -> {
					start.await();
					return http.send(request, BodyHandlers.ofString());
				}));
			}
			start.countDown();
		}

		int stored = 0;
		for (var result : results) {
			assertThat(result.get().statusCode()).isEqualTo(202);
			if (!JsonPath.<Boolean>read(result.get().body(), "$.duplicate")) {
				stored++;
			}
		}
		assertThat(stored).isEqualTo(1);
		assertThat(results.stream().map((r) -> JsonPath.<String>read(r.resultNow().body(), "$.eventId")).distinct())
			.hasSize(1);
		assertThat(events()).isEqualTo(1);
		assertThat(deliveries()).isEqualTo(1);
	}

	@Test
	void anEventIsNotStoredWithoutItsDeliveries() throws Exception {
		addDestination("https://93.184.215.14/a");
		jdbc.sql("ALTER TABLE delivery ADD CONSTRAINT test_reject_all CHECK (false) NOT VALID").update();
		try {
			assertRejected(send("evt_1", BODY), 500);
		}
		finally {
			jdbc.sql("ALTER TABLE delivery DROP CONSTRAINT test_reject_all").update();
		}
		assertThat(send("evt_1", BODY).statusCode()).isEqualTo(202); // so the sender's retry still works
		assertThat(deliveries()).isEqualTo(1);
	}

	@Test
	void aReusedIdWithADifferentBodyIsAConflict() throws Exception {
		addDestination("https://93.184.215.14/a");
		assertThat(send("evt_1", BODY).statusCode()).isEqualTo(202);

		var conflict = send("evt_1", "{}".getBytes(UTF_8));
		assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
		assertThat(conflict.headers().firstValue("content-type")).hasValue("application/problem+json");
		assertThat(jdbc.sql("SELECT body FROM event WHERE source_id = ?::uuid").param(source).query(byte[].class).single())
			.isEqualTo(BODY);
		assertThat(deliveries()).isEqualTo(1);

		var repeated = send("evt_1", BODY);
		assertThat(repeated.statusCode()).isEqualTo(202);
		assertThat((Boolean) JsonPath.read(repeated.body(), "$.duplicate")).isTrue();
	}

	@Test
	void badSignatureIsRejected() throws Exception {
		key = new byte[32];
		assertRejected(send("evt_1", BODY), 401);
	}

	@Test
	void aReplacedSecretStopsWorkingAtOnce() throws Exception {
		var replaced = api("/api/sources/" + source + "/secret", "");
		assertThat(replaced.statusCode()).as(replaced.body()).isEqualTo(200);
		assertRejected(send("evt_1", BODY), 401);

		String secret = JsonPath.read(replaced.body(), "$.signingSecret");
		key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
		assertThat(send("evt_1", BODY).statusCode()).isEqualTo(202);
	}

	/** Otherwise whoever runs one destination could send fake events to all the others. */
	@Test
	void aDestinationsSecretCannotSignEvents() throws Exception {
		var destination = api("/api/sources/" + source + "/destinations", "{\"url\": \"https://93.184.215.14/a\"}");
		String secret = JsonPath.read(destination.body(), "$.signingSecret");
		key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
		assertRejected(send("evt_1", BODY), 401);
	}

	@Test
	void oldTimestampIsRejected() throws Exception {
		var old = request("evt_1", Instant.now().minusSeconds(360).getEpochSecond(), BODY);
		assertRejected(http.send(old, BodyHandlers.ofString()), 401);
	}

	@Test
	void missingHeadersAreRejected() throws Exception {
		var bare = HttpRequest.newBuilder(uri("/ingest/" + source)).POST(HttpRequest.BodyPublishers.ofByteArray(BODY));
		assertRejected(http.send(bare.build(), BodyHandlers.ofString()), 401);
	}

	@Test
	void unknownSourceLooksLikeABadSignature() throws Exception {
		String known = source;
		key = new byte[32];
		var badSignature = send("evt_1", BODY);
		source = UUID.randomUUID().toString();
		var unknown = send("evt_1", BODY);
		assertRejected(unknown, 401);
		assertThat(unknown.body().replace(source, known)).isEqualTo(badSignature.body());
	}

	@ParameterizedTest
	@ValueSource(strings = { "has.dot", "has space" })
	void unsafeEventIdIsRejected(String id) throws Exception {
		assertRejected(send(id, BODY), 400);
	}

	@Test
	void bodyLimitIsOneMebibyte() throws Exception {
		assertThat(send("evt_max", new byte[1024 * 1024]).statusCode()).isEqualTo(202);
		assertThat(send("evt_big", new byte[1024 * 1024 + 1]).statusCode()).isEqualTo(413);
		assertThat(events()).isEqualTo(1);
	}

	@Test
	void multipartBodyIsStoredExactly() throws Exception {
		byte[] body = "--X\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1\r\n--X--\r\n".getBytes(UTF_8);
		var response = sendWithHeader("content-type", "multipart/form-data; boundary=X", body);
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		assertThat(jdbc.sql("SELECT body FROM event WHERE source_id = ?::uuid").param(source).query(byte[].class).single())
			.isEqualTo(body);
	}

	/** Senders choose these headers for their own reasons. Only the signature decides whether an event is accepted. */
	@ParameterizedTest
	@CsvSource({ "accept,text/plain", "authorization,Basic eDp5", "authorization,Basic broken" })
	void unrelatedSenderHeadersAreIgnored(String name, String value) throws Exception {
		var response = sendWithHeader(name, value, BODY);
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		assertThat((Boolean) JsonPath.read(response.body(), "$.duplicate")).isFalse();
		assertThat(events()).isEqualTo(1);
	}

	private HttpResponse<String> sendWithHeader(String name, String value, byte[] body) throws Exception {
		var request = HttpRequest.newBuilder(request("evt_1", Instant.now().getEpochSecond(), body), (n, v) -> true)
			.setHeader(name, value)
			.build();
		return http.send(request, BodyHandlers.ofString());
	}

	private void assertRejected(HttpResponse<String> response, int status) {
		assertThat(response.statusCode()).isEqualTo(status);
		assertThat(response.headers().firstValue("content-type")).hasValue("application/problem+json");
		assertThat(events()).isZero();
	}

	private long events() {
		return jdbc.sql("SELECT count(*) FROM event WHERE source_id = ?::uuid").param(source).query(Long.class).single();
	}

	private long deliveries() {
		return jdbc.sql("""
				SELECT count(*) FROM delivery d JOIN event e ON e.id = d.event_id
				WHERE e.source_id = ?::uuid AND d.status = 'PENDING'
				""").param(source).query(Long.class).single();
	}

	private void addDestination(String url) throws Exception {
		assertThat(api("/api/sources/" + source + "/destinations", "{\"url\": \"" + url + "\"}").statusCode())
			.isEqualTo(201);
	}

	private HttpResponse<String> send(String id, byte[] body) throws Exception {
		return http.send(request(id, Instant.now().getEpochSecond(), body), BodyHandlers.ofString());
	}

	private HttpRequest request(String id, long timestamp, byte[] body) {
		return HttpRequest.newBuilder(uri("/ingest/" + source))
			.header("content-type", "application/json")
			.header("webhook-id", id)
			.header("webhook-timestamp", "" + timestamp)
			.header("webhook-signature", WebhookSignature.sign(key, id, timestamp, body))
			.POST(HttpRequest.BodyPublishers.ofByteArray(body))
			.build();
	}

	private HttpResponse<String> api(String path, String json) throws Exception {
		String credentials = Base64.getEncoder().encodeToString("admin:test-only-password".getBytes(UTF_8));
		return http.send(HttpRequest.newBuilder(uri(path))
			.header("authorization", "Basic " + credentials)
			.header("content-type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + port + path);
	}

}
