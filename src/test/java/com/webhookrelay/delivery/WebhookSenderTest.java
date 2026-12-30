package com.webhookrelay.delivery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.http.client.InetAddressFilter;

import com.webhookrelay.event.WebhookSignature;

class WebhookSenderTest {

	private static final byte[] KEY = new byte[32];

	private static final byte[] BODY = "{ \"n\":  1 }".getBytes(UTF_8);

	private static final InetAddressFilter LOCAL_ALLOWED = InetAddressFilter.externalAddresses().or("127.0.0.0/8");

	private final List<Headers> received = new CopyOnWriteArrayList<>();

	private final List<byte[]> bodies = new CopyOnWriteArrayList<>();

	private HttpServer server;

	private volatile int answer = 200;

	@BeforeEach
	void startDestination() throws Exception {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.createContext("/", (exchange) -> {
			received.add(exchange.getRequestHeaders());
			bodies.add(exchange.getRequestBody().readAllBytes());
			exchange.getResponseHeaders().add("Location", "/elsewhere");
			exchange.getResponseHeaders().add("Set-Cookie", "session=1");
			exchange.sendResponseHeaders(answer, -1);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stopDestination() {
		server.stop(0);
	}

	@Test
	void sendsTheExactBodyWithAFreshValidSignature() {
		var result = send(LOCAL_ALLOWED, "127.0.0.1");
		assertThat(result).isEqualTo(new WebhookSender.Result(200, null));
		assertThat(bodies.getFirst()).isEqualTo(BODY);
		var headers = received.getFirst();
		assertThat(headers.getFirst("content-type")).isEqualTo("application/json");
		assertThat(headers.getFirst("webhook-id")).isEqualTo("evt_1");
		long timestamp = Long.parseLong(headers.getFirst("webhook-timestamp"));
		assertThat(timestamp).isCloseTo(Instant.now().getEpochSecond(), org.assertj.core.data.Offset.offset(5L));
		assertThat(headers.getFirst("webhook-signature"))
			.isEqualTo(WebhookSignature.sign(KEY, "evt_1", timestamp, BODY));
	}

	@ParameterizedTest
	@ValueSource(ints = { 302, 307, 400, 429, 500, 503 })
	void anyOtherStatusIsOneFailedRequest(int status) {
		answer = status; // no hidden retry, and no redirect that could lead to a private address
		var result = send(LOCAL_ALLOWED, "127.0.0.1");
		assertThat(result).isEqualTo(new WebhookSender.Result(status, "HTTP " + status));
		assertThat(received).hasSize(1);
	}

	@Test
	void cookiesAreNotRemembered() {
		var sender = new WebhookSender(LOCAL_ALLOWED, Duration.ofSeconds(5));
		sender.send(url("127.0.0.1"), "evt_1", null, null, BODY, KEY);
		sender.send(url("127.0.0.1"), "evt_2", null, null, BODY, KEY);
		assertThat(received).hasSize(2);
		assertThat(received.get(1)).doesNotContainKey("Cookie");
	}

	@ParameterizedTest
	@ValueSource(strings = { "127.0.0.1", "localhost" })
	void privateAddressIsBlockedWhenConnecting(String host) {
		var result = send(InetAddressFilter.externalAddresses(), host);
		assertThat(result.httpStatus()).isNull();
		assertThat(result.error()).contains("private or local network address");
		assertThat(received).isEmpty();
	}

	@Test
	void refusedConnectionIsAFailure() {
		server.stop(0);
		var result = send(LOCAL_ALLOWED, "127.0.0.1");
		assertThat(result.httpStatus()).isNull();
		assertThat(result.error()).contains("refused");
	}

	@Test
	void timeLimitCoversTheWholeRequestEvenIfTheDestinationKeepsTrickling() throws Exception {
		try (var slow = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
			Thread.startVirtualThread(() -> {
				try (var socket = slow.accept()) {
					var out = socket.getOutputStream();
					out.write("HTTP/1.1 200 OK\r\n".getBytes(UTF_8));
					while (true) { // never quiet long enough for an ordinary read timeout
						out.write("X-Wait: 1\r\n".getBytes(UTF_8));
						out.flush();
						Thread.sleep(50);
					}
				}
				catch (Exception ex) {
					// the sender hung up, as it should
				}
			});
			var started = Instant.now();
			var result = new WebhookSender(LOCAL_ALLOWED, Duration.ofMillis(500))
				.send("http://127.0.0.1:" + slow.getLocalPort(), "evt_1", null, null, BODY, KEY);
			assertThat(result.httpStatus()).isNull();
			assertThat(result.error()).contains("No complete response within");
			assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(3));
		}
	}

	private WebhookSender.Result send(InetAddressFilter allowed, String host) {
		return new WebhookSender(allowed, Duration.ofSeconds(5)).send(url(host), "evt_1", "application/json", null, BODY, KEY);
	}

	private String url(String host) {
		return "http://" + host + ":" + server.getAddress().getPort() + "/hook";
	}

}
