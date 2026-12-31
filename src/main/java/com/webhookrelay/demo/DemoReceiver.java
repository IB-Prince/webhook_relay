package com.webhookrelay.demo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

import com.webhookrelay.event.WebhookSignature;

/**
 * Plays the shops that receive events in a public demo. It listens only on this machine, so visitors cannot reach it,
 * and accepts only what the relay signed for the current samples.
 */
@Component
@ConditionalOnBooleanProperty("relay.demo")
class DemoReceiver {

	/** @param failures how many requests for one event are answered with 503 before the shop works */
	record Shop(byte[] key, int failures) {
	}

	private final HttpServer server;

	private volatile Map<String, Shop> shops = Map.of(); // by path

	private final Map<String, Integer> requests = new ConcurrentHashMap<>(); // by webhook-id

	DemoReceiver() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.server.createContext("/", this::receive);
		this.server.start();
	}

	String url(String path) {
		return "http://127.0.0.1:" + server.getAddress().getPort() + path;
	}

	/** Late requests for older samples have an old signature, so they are rejected and not counted. */
	void replaceShops(Map<String, Shop> shops) {
		this.shops = Map.copyOf(shops);
		requests.clear();
	}

	private void receive(HttpExchange exchange) throws IOException {
		try (exchange) {
			exchange.sendResponseHeaders(answer(exchange), -1);
		}
	}

	private int answer(HttpExchange exchange) throws IOException {
		Shop shop = shops.get(exchange.getRequestURI().getPath());
		var headers = exchange.getRequestHeaders();
		String id = headers.getFirst("webhook-id");
		String timestamp = headers.getFirst("webhook-timestamp");
		String signature = headers.getFirst("webhook-signature");
		byte[] body = exchange.getRequestBody().readAllBytes();
		if (shop == null || id == null || timestamp == null || signature == null
				|| !WebhookSignature.isValid(shop.key(), id, timestamp, signature, body, Instant.now())) {
			return 401;
		}
		return (requests.merge(id, 1, Integer::sum) <= shop.failures()) ? 503 : 200;
	}

	@PreDestroy
	void stop() {
		server.stop(0);
	}

}
