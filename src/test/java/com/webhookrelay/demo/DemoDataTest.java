package com.webhookrelay.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.support.TransactionTemplate;

import com.webhookrelay.TestcontainersConfiguration;
import com.webhookrelay.settings.InvalidSettingException;

/** The real worker delivers the samples to the built-in receiver. */
@SpringBootTest(properties = { "relay.demo=true", "relay.worker.enabled=true", "relay.worker.poll-interval=20ms",
		"relay.retry-base-delay=1ms" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DemoDataTest {

	private static final String[] SAMPLES = { "order_1:SUCCEEDED:1", "order_2:SUCCEEDED:1", "order_3:SUCCEEDED:3",
			"order_4:DEAD:8", "order_5:DEAD:8", "order_6:DEAD:8", "order_7:DEAD:8" };

	@Autowired
	DemoData demo;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	MockMvcTester mvc;

	@Autowired
	TransactionTemplate transaction;

	@BeforeEach
	void freshSamples() {
		demo.reset();
	}

	@Test
	void samplesIncludeSuccessesARecoveryAndDeadLetters() {
		awaitDeliveries(SAMPLES);
	}

	@Test
	void replayDeliversToTheRepairedShopButNotToTheClosedOne() {
		awaitDeliveries(SAMPLES);
		replay("order_4");
		replay("order_7");
		awaitDeliveries("order_1:SUCCEEDED:1", "order_2:SUCCEEDED:1", "order_3:SUCCEEDED:3", "order_4:SUCCEEDED:9",
				"order_5:DEAD:8", "order_6:DEAD:8", "order_7:DEAD:16");
	}

	@Test
	void resetRemovesEverythingAndBringsTheDeadLettersBack() {
		awaitDeliveries(SAMPLES);
		replay("order_4");
		insertSource("Added by the admin");
		demo.reset();
		assertThat(sources()).hasSize(4).allMatch((name) -> name.startsWith("Demo "));
		awaitDeliveries(SAMPLES);
	}

	@Test
	void startRefusesToEraseSourcesThatAreNotSamples() {
		insertSource("Real shop");
		assertThatThrownBy(demo::start).isInstanceOf(InvalidSettingException.class).hasMessageContaining("RELAY_DEMO");
		assertThat(sources()).contains("Real shop");
	}

	/** The lock is held longer than one try waits, so the first try has to give up. */
	@Test
	void resetTriesAgainWhenATableIsLocked() throws Exception {
		insertSource("Added by the admin");
		var locked = new CountDownLatch(1);
		var other = CompletableFuture.runAsync(() -> transaction.executeWithoutResult((status) -> {
			jdbc.sql("LOCK TABLE delivery_attempt IN ROW EXCLUSIVE MODE").update();
			locked.countDown();
			jdbc.sql("SELECT pg_sleep(0.8)").query((row) -> {
			});
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
		demo.reset();
		other.join();
		assertThat(sources()).hasSize(4);
	}

	@Test
	void restartReplacesOldSamples() {
		demo.start();
		assertThat(sources()).hasSize(4);
		awaitDeliveries(SAMPLES);
	}

	@Test
	void receiverRejectsARequestThatTheRelayDidNotSign() throws Exception {
		String url = jdbc.sql("SELECT url FROM destination ORDER BY url LIMIT 1").query(String.class).single();
		var request = HttpRequest.newBuilder(URI.create(url))
			.header("webhook-id", "order_1")
			.header("webhook-timestamp", String.valueOf(System.currentTimeMillis() / 1000))
			.header("webhook-signature", "v1,forged")
			.POST(HttpRequest.BodyPublishers.ofString("{}"))
			.build();
		assertThat(HttpClient.newHttpClient().send(request, BodyHandlers.discarding()).statusCode()).isEqualTo(401);
	}

	/** Without this, a normal relay would lose its data at the next start. */
	@ParameterizedTest
	@ValueSource(strings = { "relay.demo=false", "relay.demo=", "other=true" })
	void doesNotExistUnlessDemoModeIsOn(String property) {
		new ApplicationContextRunner().withUserConfiguration(DemoData.class)
			.withPropertyValues(property)
			.run((context) -> assertThat(context).hasNotFailed().doesNotHaveBean(DemoData.class));
	}

	private void insertSource(String name) {
		jdbc.sql("INSERT INTO source (name, signing_secret) VALUES (?, '')").param(name).update();
	}

	private List<String> sources() {
		return jdbc.sql("SELECT name FROM source").query(String.class).list();
	}

	private void replay(String order) {
		String id = jdbc.sql("SELECT d.id FROM delivery d JOIN event e ON e.id = d.event_id WHERE e.external_id = ?")
			.param(order)
			.query(String.class)
			.single();
		assertThat(mvc.post().uri("/api/deliveries/" + id + "/replay")).hasStatus(202);
	}

	private void awaitDeliveries(String... expected) {
		await().atMost(Duration.ofSeconds(30))
			.pollInterval(Duration.ofMillis(50))
			.untilAsserted(() -> assertThat(jdbc.sql("""
					SELECT e.external_id || ':' || d.status || ':' ||
					       (SELECT count(*) FROM delivery_attempt WHERE delivery_id = d.id)
					FROM delivery d JOIN event e ON e.id = d.event_id ORDER BY e.external_id
					""").query(String.class).list()).containsExactly(expected));
	}

}
