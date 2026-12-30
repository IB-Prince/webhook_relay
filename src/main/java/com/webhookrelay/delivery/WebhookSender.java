package com.webhookrelay.delivery;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.FilteredHostException;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpComponentsHttpClientBuilder;
import org.springframework.boot.http.client.HttpCookieHandling;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.stereotype.Component;

import com.webhookrelay.event.WebhookSignature;

/**
 * Sends one signed request. The Apache client is used on purpose: it filters the addresses it really connects to, while
 * the JDK client looks the host up a second time, so changing DNS could get around the filter.
 */
@Component
class WebhookSender {

	static final int MAX_CONCURRENT = 10;

	static final Duration TIME_LIMIT = Duration.ofSeconds(15);

	/** @param error null only for a 2xx response */
	record Result(Integer httpStatus, String error) {
	}

	private final CloseableHttpClient http;

	private final Duration timeLimit;

	private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

	@Autowired
	WebhookSender(InetAddressFilter allowed) {
		this(allowed, TIME_LIMIT);
	}

	WebhookSender(InetAddressFilter allowed, Duration timeLimit) {
		this.timeLimit = timeLimit;
		var settings = HttpClientSettings.defaults()
			.withInetAddressFilter(allowed)
			.withRedirects(HttpRedirects.DONT_FOLLOW)
			.withCookieHandling(HttpCookieHandling.DISABLE)
			.withTimeouts(timeLimit, timeLimit);
		this.http = new HttpComponentsHttpClientBuilder()
			// Apache would silently repeat a request after a 503, so our attempt count would be wrong.
			.withCustomizer(HttpClientBuilder::disableAutomaticRetries)
			.withConnectionManagerCustomizer(
					(connections) -> connections.setMaxConnPerRoute(MAX_CONCURRENT).setMaxConnTotal(MAX_CONCURRENT))
			.build(settings);
	}

	Result send(String url, String id, String contentType, String contentEncoding, byte[] body, byte[] key) {
		long timestamp = Instant.now().getEpochSecond();
		var request = new HttpPost(URI.create(url));
		request.setHeader("User-Agent", "webhook-relay");
		request.setHeader("webhook-id", id);
		request.setHeader("webhook-timestamp", timestamp);
		request.setHeader("webhook-signature", WebhookSignature.sign(key, id, timestamp, body));
		if (contentType != null) {
			request.setHeader("Content-Type", contentType);
		}
		if (contentEncoding != null) {
			request.setHeader("Content-Encoding", contentEncoding);
		}
		request.setEntity(new ByteArrayEntity(body, null));

		// Socket timeouts restart with every byte received, so a separate limit covers the whole request.
		var response = threads.submit(() -> execute(request));
		try {
			int status = response.get(timeLimit.toMillis(), TimeUnit.MILLISECONDS);
			return new Result(status, (status >= 200 && status < 300) ? null : "HTTP " + status);
		}
		catch (TimeoutException ex) {
			return new Result(null, "No complete response within " + timeLimit.toMillis() + " ms");
		}
		catch (ExecutionException ex) {
			return new Result(null, describe(ex.getCause()));
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return new Result(null, "Interrupted while sending");
		}
		finally {
			request.cancel(); // closes the connection if the request is still running
			response.cancel(true);
		}
	}

	/** Reads only the status. Closing without reading the body means a huge response cannot slow us down. */
	private int execute(HttpPost request) throws Exception {
		try (var response = http.executeOpen(null, request, null)) {
			return response.getCode();
		}
	}

	private static String describe(Throwable cause) {
		if (cause instanceof FilteredHostException) {
			return "Blocked: the host resolves to a private or local network address";
		}
		String text = cause.getClass().getSimpleName() + ": " + cause.getMessage();
		return text.substring(0, Math.min(text.length(), 500));
	}

}
