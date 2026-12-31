package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.webhookrelay.TestcontainersConfiguration;

/** Viewing and replay, with the background worker turned off so nothing changes by itself. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DeliveryApiTest {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	DeliveryQueue queue;

	@Autowired
	JdbcClient jdbc;

	@BeforeEach
	@AfterEach
	void emptyDatabase() {
		jdbc.sql("TRUNCATE source CASCADE").update();
	}

	@Test
	void eventsAreListedNewestFirstInPages() {
		insertEvents(3);
		var first = get("/api/events?size=2");
		assertThat(first).hasStatusOk();
		assertThat(first).bodyJson().extractingPath("$.items[*].externalId").asArray().containsExactly("evt_3", "evt_2");
		assertThat(first).bodyJson().extractingPath("$.hasNext").isEqualTo(true);
		assertThat(first).bodyJson().extractingPath("$.items[0].source").isEqualTo("shop");
		assertThat(first).bodyJson().extractingPath("$.items[0].pending").isEqualTo(1);

		var second = get("/api/events?size=2&page=1");
		assertThat(second).bodyJson().extractingPath("$.items[*].externalId").asArray().containsExactly("evt_1");
		assertThat(second).bodyJson().extractingPath("$.hasNext").isEqualTo(false);
	}

	@Test
	void eventDetailShowsEveryAttempt() {
		insertEvents(1);
		queue.fail(queue.claim(Set.of()).orElseThrow(), 500, "HTTP 500", Duration.ZERO);
		queue.succeed(queue.claim(Set.of()).orElseThrow(), 200);

		var response = get("/api/events/" + jdbc.sql("SELECT id FROM event").query(UUID.class).single());
		assertThat(response).hasStatusOk();
		assertThat(response).bodyJson().extractingPath("$.externalId").isEqualTo("evt_1");
		assertThat(response).bodyJson().extractingPath("$.deliveries[0].status").isEqualTo("SUCCEEDED");
		assertThat(response).bodyJson().extractingPath("$.deliveries[0].url").isEqualTo("https://example.com/hook");
		assertThat(response).bodyJson()
			.extractingPath("$.deliveries[0].attempts[*].outcome")
			.asArray()
			.containsExactly("FAILED", "SUCCEEDED");
		assertThat(response).bodyJson().extractingPath("$.deliveries[0].attempts[0].error").isEqualTo("HTTP 500");
	}

	@Test
	void deadLetterListShowsOnlyDeadDeliveriesWithTheLastError() {
		insertEvents(2);
		makeOneDead();
		var response = get("/api/deliveries?status=DEAD");
		assertThat(response).hasStatusOk();
		assertThat(response).bodyJson().extractingPath("$.items.length()").isEqualTo(1);
		assertThat(response).bodyJson().extractingPath("$.items[0].status").isEqualTo("DEAD");
		assertThat(response).bodyJson().extractingPath("$.items[0].lastError").isEqualTo("HTTP 503");
	}

	@Test
	void statsCountDeadAndWaitingDeliveries() {
		assertStats(0, 0, 0);
		insertEvents(3);
		makeOneDead(); // the other two are not due for an hour
		assertStats(1, 2, 0);
	}

	@Test
	void statsShowHowLongTheOldestDueDeliveryHasWaitedUnlessItsDestinationIsDisabled() {
		insertEvents(2);
		jdbc.sql("UPDATE delivery SET next_attempt_at = now() - interval '1 hour'").update();
		assertThat(get("/api/stats")).bodyJson()
			.extractingPath("$.oldestOverdueSeconds")
			.asNumber()
			.satisfies((seconds) -> assertThat(seconds.longValue()).isBetween(3600L, 3630L));

		jdbc.sql("UPDATE destination SET enabled = false").update();
		assertStats(0, 2, 0);
	}

	private void assertStats(int dead, int waiting, int oldestOverdueSeconds) {
		var response = get("/api/stats");
		assertThat(response).hasStatusOk();
		assertThat(response).bodyJson().extractingPath("$.dead").isEqualTo(dead);
		assertThat(response).bodyJson().extractingPath("$.waiting").isEqualTo(waiting);
		assertThat(response).bodyJson().extractingPath("$.oldestOverdueSeconds").isEqualTo(oldestOverdueSeconds);
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/events?size=0", "/api/events?size=101", "/api/events?page=-1",
			"/api/deliveries?status=LOST", "/api/events/not-an-id" })
	void badParametersAreRejected(String path) {
		assertProblem(get(path), 400);
	}

	@Test
	void unknownIdsAreNotFound() {
		assertProblem(get("/api/events/" + UUID.randomUUID()), 404);
		assertProblem(replay(UUID.randomUUID()), 404);
	}

	@Test
	void replayStartsANewRunAndKeepsTheOldAttempts() {
		insertEvents(1);
		UUID id = makeOneDead();
		assertThat(replay(id)).hasStatus(202);

		var delivery = queue.claim(Set.of()).orElseThrow();
		assertThat(delivery.id()).isEqualTo(id);
		assertThat(delivery.run()).isEqualTo(2);
		assertThat(delivery.attemptCount()).isEqualTo(1);
		assertThat(jdbc.sql("SELECT count(*) FROM delivery_attempt WHERE run = 1").query(Long.class).single())
			.isEqualTo(8);
	}

	@Test
	void aSucceededDeliveryCanBeReplayedButOnlyOncePerClick() {
		insertEvents(1);
		var delivery = queue.claim(Set.of()).orElseThrow();
		assertProblem(replay(delivery.id()), 409); // being sent right now
		queue.succeed(delivery, 200);
		assertThat(replay(delivery.id())).hasStatus(202);
		assertProblem(replay(delivery.id()), 409); // already waiting
	}

	@Test
	void viewingAndReplayNeedAdminCredentials() {
		assertThat(mvc.get().uri("/api/events")).hasStatus(401);
		assertThat(mvc.get().uri("/api/deliveries")).hasStatus(401);
		assertThat(mvc.get().uri("/api/stats")).hasStatus(401);
		assertThat(mvc.post().uri("/api/deliveries/" + UUID.randomUUID() + "/replay")).hasStatus(401);
	}

	@ParameterizedTest
	@ValueSource(strings = { "/", "/dashboard.js", "/dashboard.css" })
	void dashboardFilesArePublicBecauseTheyContainNoData(String path) {
		assertThat(mvc.get().uri(path)).hasStatusOk();
	}

	private UUID makeOneDead() {
		var delivery = queue.claim(Set.of()).orElseThrow();
		jdbc.sql("UPDATE delivery SET next_attempt_at = now() + interval '1 hour' WHERE id <> ?")
			.param(delivery.id())
			.update();
		queue.fail(delivery, 503, "HTTP 503", Duration.ZERO);
		for (int i = 2; i <= 8; i++) {
			queue.fail(queue.claim(Set.of()).orElseThrow(), 503, "HTTP 503", Duration.ZERO);
		}
		return delivery.id();
	}

	private void insertEvents(int count) {
		jdbc.sql("""
				WITH s AS (INSERT INTO source (name, signing_secret) VALUES ('shop', '\\x01') RETURNING id),
				d AS (INSERT INTO destination (source_id, signing_secret, url) SELECT id, '\\x01', 'https://example.com/hook' FROM s RETURNING id),
				e AS (INSERT INTO event (source_id, external_id, body, received_at)
				      SELECT s.id, 'evt_' || n, '{}', now() - (10 - n) * interval '1 minute'
				      FROM s, generate_series(1, ?) n RETURNING id)
				INSERT INTO delivery (source_id, event_id, destination_id) SELECT s.id, e.id, d.id FROM s, e, d
				""").param(count).update();
	}

	private MvcTestResult get(String path) {
		return mvc.get().uri(path).with(httpBasic("admin", "test-only-password")).exchange();
	}

	private MvcTestResult replay(UUID id) {
		return mvc.post()
			.uri("/api/deliveries/" + id + "/replay")
			.with(httpBasic("admin", "test-only-password"))
			.exchange();
	}

	private static void assertProblem(MvcTestResult response, int status) {
		assertThat(response).hasStatus(status).hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

}
