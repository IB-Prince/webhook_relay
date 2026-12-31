package com.webhookrelay.demo;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.webhookrelay.event.EventStore;
import com.webhookrelay.settings.InvalidSettingException;
import com.webhookrelay.source.SecretCipher;

/** Fills a public demo with samples, and ERASES THE WHOLE DATABASE to restore them at every start and once a day. */
@Component
@ConditionalOnBooleanProperty("relay.demo")
class DemoData {

	private record Sample(String name, String path, int failures, List<String> orders) {
	}

	private static final int ONE_RUN = 8; // attempts before a delivery becomes a dead letter

	private static final List<Sample> SAMPLES = List.of(
			new Sample("Demo healthy shop", "/healthy", 0, List.of("order_1", "order_2")),
			new Sample("Demo flaky shop", "/flaky", 2, List.of("order_3")),
			new Sample("Demo repaired shop", "/repaired", ONE_RUN, List.of("order_4", "order_5", "order_6")),
			new Sample("Demo closed shop", "/closed", Integer.MAX_VALUE, List.of("order_7")));

	private static final int TRIES = 10;

	private static final Logger log = LoggerFactory.getLogger(DemoData.class);

	private final SecureRandom random = new SecureRandom();

	private final JdbcClient jdbc;

	private final TransactionTemplate transaction;

	private final SecretCipher cipher;

	private final EventStore events;

	private final DemoReceiver receiver;

	DemoData(JdbcClient jdbc, TransactionTemplate transaction, SecretCipher cipher, EventStore events,
			DemoReceiver receiver) {
		this.jdbc = jdbc;
		this.transaction = transaction;
		this.cipher = cipher;
		this.events = events;
		this.receiver = receiver;
	}

	/** Runs before the worker and the web server start. The names are the only sign that the data is ours to erase. */
	@PostConstruct
	void start() {
		int others = jdbc.sql("SELECT count(*) FROM source WHERE name <> ALL (?::text[])")
			.param(SAMPLES.stream().map(Sample::name).toArray(String[]::new))
			.query(Integer.class)
			.single();
		if (others > 0) {
			throw new InvalidSettingException("RELAY_DEMO is true, which erases the database, but the database has "
					+ others + " sources that are not demo samples. Use an empty database or set RELAY_DEMO to false.");
		}
		reset();
	}

	/**
	 * TRUNCATE needs every table, so it can deadlock with the worker. Giving up before PostgreSQL looks for a deadlock,
	 * which takes 1 second, means the reset is tried again and nobody else gets an error.
	 */
	@Scheduled(cron = "0 0 0 * * *", zone = "UTC")
	void reset() {
		for (int attempt = 1;; attempt++) {
			try {
				transaction.executeWithoutResult((status) -> replaceEverything());
				log.info("The demo data was reset");
				return;
			}
			catch (DataAccessException ex) {
				if (attempt == TRIES) {
					throw ex;
				}
			}
		}
	}

	private void replaceEverything() {
		jdbc.sql("SET LOCAL lock_timeout = '500ms'").update();
		jdbc.sql("TRUNCATE source CASCADE").update();
		Map<String, DemoReceiver.Shop> shops = new HashMap<>();
		for (Sample sample : SAMPLES) {
			byte[] key = newSecret();
			shops.put(sample.path(), new DemoReceiver.Shop(key, sample.failures()));
			UUID source = jdbc.sql("INSERT INTO source (name, signing_secret) VALUES (?, ?) RETURNING id")
				.params(sample.name(), cipher.encrypt(newSecret()))
				.query(UUID.class)
				.single();
			jdbc.sql("INSERT INTO destination (source_id, url, signing_secret) VALUES (?, ?, ?)")
				.params(source, receiver.url(sample.path()), cipher.encrypt(key))
				.update();
			for (String order : sample.orders()) {
				String body = "{\"type\":\"order.paid\",\"order\":\"" + order
						+ "\",\"amountMinor\":4200,\"currency\":\"EUR\"}";
				events.save(source, order, "application/json", null, body.getBytes(UTF_8));
			}
		}
		receiver.replaceShops(shops);
	}

	private byte[] newSecret() {
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		return secret;
	}

}
