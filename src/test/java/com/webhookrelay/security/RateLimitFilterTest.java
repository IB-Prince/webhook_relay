package com.webhookrelay.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import tools.jackson.databind.json.JsonMapper;

class RateLimitFilterTest {

	private static final String REPLAY = "/api/deliveries/1/replay";

	private Instant now = Instant.parse("2026-12-31T10:00:15Z");

	private final RateLimitFilter filter = new RateLimitFilter(JsonMapper.shared(), () -> now);

	/** What the rest of the application answers when a request gets through. */
	private int answer = 200;

	@ParameterizedTest
	@CsvSource({ "GET, /api/events, 240", "GET, /swagger-ui/index.html, 40", "GET, /%73wagger-ui/index.html, 40",
			"GET, /v3/api-docs, 40", "POST, " + REPLAY + ", 20", "PATCH, /api/sources/1/destinations/2, 20",
			"POST, /ingest/1, 60" })
	void eachVisitorHasALimitPerMinute(String method, String uri, int limit) throws Exception {
		assertThat(allowed(limit + 5, method, uri, "1.1.1.1")).isEqualTo(limit);
		assertThat(allowed(1, method, uri, "2.2.2.2")).isEqualTo(1);
		now = now.plusSeconds(60);
		assertThat(allowed(1, method, uri, "1.1.1.1")).isEqualTo(1);
	}

	@Test
	void tooManyRequestsIsAProblemThatSaysWhenToTryAgain() throws Exception {
		allowed(20, "POST", REPLAY, "1.1.1.1");
		var response = send("POST", REPLAY, "1.1.1.1", null);
		assertThat(response.getStatus()).isEqualTo(429);
		assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(response.getHeader("Retry-After")).isEqualTo("45");
		assertThat(response.getContentAsString()).contains("Too many requests");
	}

	/** Holds even if every request pretends to come from another address. */
	@Test
	void allVisitorsTogetherHaveALimitPerMinute() throws Exception {
		int allowed = 0;
		for (int i = 0; i < 100; i++) {
			allowed += allowed(1, "POST", REPLAY, "10.0.0." + i);
		}
		assertThat(allowed).isEqualTo(60);
	}

	@Test
	void oneBlockedVisitorDoesNotUseUpTheLimitOfTheOthers() throws Exception {
		allowed(500, "POST", REPLAY, "1.1.1.1");
		assertThat(allowed(20, "POST", REPLAY, "2.2.2.2")).isEqualTo(20);
	}

	@Test
	void changesAlsoHaveALimitPerDay() throws Exception {
		int allowed = 0;
		for (int minute = 0; minute < 100; minute++) {
			allowed += allowed(20, "POST", REPLAY, "1.1.1.1");
			now = now.plusSeconds(60);
		}
		assertThat(allowed).isEqualTo(1000);
		assertThat(allowed(1, "GET", "/api/events", "1.1.1.1")).isEqualTo(1);
		assertThat(send("POST", REPLAY, "1.1.1.1", null).getHeader("Retry-After"))
			.isEqualTo(String.valueOf(Duration.between(now, Instant.parse("2027-01-01T00:00:00Z")).toSeconds()));
		now = Instant.parse("2027-01-01T00:00:00Z");
		assertThat(allowed(1, "POST", REPLAY, "1.1.1.1")).isEqualTo(1);
	}

	@Test
	void wrongPasswordsAreLimitedOnEveryPathThatChecksThem() throws Exception {
		answer = 401;
		int checked = 0;
		for (int i = 0; i < 20; i++) {
			String uri = (i % 2 == 0) ? "/api/events" : "/actuator/health";
			checked += (send("GET", uri, "1.1.1.1", "Basic wrong").getStatus() == 401) ? 1 : 0;
		}
		assertThat(checked).isEqualTo(10);
		answer = 200;
		assertThat(allowed(1, "GET", "/api/events", "1.1.1.1")).as("viewing without a login").isEqualTo(1);
	}

	/** The dashboard sends the password with every refresh. */
	@Test
	void correctPasswordsAreNotCounted() throws Exception {
		for (int i = 0; i < 100; i++) {
			assertThat(send("GET", "/api/events", "1.1.1.1", "Basic right").getStatus()).isEqualTo(200);
		}
	}

	/** Otherwise a flood of requests would make the platform think the application is broken and restart it. */
	@Test
	void theHealthCheckOfThePlatformIsNeverRefused() throws Exception {
		assertThat(allowed(2000, "GET", "/actuator/health/liveness", "1.1.1.1")).isEqualTo(2000);
		assertThat(allowed(300, "GET", "/actuator/health", "1.1.1.1")).as("this one uses the database").isEqualTo(240);
		answer = 401;
		for (int i = 0; i < 10; i++) {
			send("GET", "/actuator/health/liveness", "2.2.2.2", "Basic wrong");
		}
		assertThat(send("GET", "/actuator/health/liveness", "2.2.2.2", "Basic wrong").getStatus()).isEqualTo(429);
	}

	@Test
	void anUnusableAddressHeaderIsIgnored() throws Exception {
		int allowed = 0;
		for (int i = 0; i < 30; i++) {
			allowed += allowed(1, "POST", REPLAY, "x".repeat(100 + i));
		}
		assertThat(allowed).isEqualTo(20); // all counted for the address of the connection
	}

	/** Behind another proxy every request may seem to come from one address, so a normal relay must not do this. */
	@Test
	void isActiveOnlyInDemoMode() {
		var runner = new ApplicationContextRunner().withBean(JsonMapper.class, JsonMapper::shared)
			.withUserConfiguration(RateLimitFilter.class);
		runner.run((context) -> assertThat(context).doesNotHaveBean(RateLimitFilter.class));
		runner.withPropertyValues("relay.demo=true")
			.run((context) -> assertThat(context).hasSingleBean(RateLimitFilter.class));
	}

	private int allowed(int requests, String method, String uri, String visitor) throws Exception {
		int allowed = 0;
		for (int i = 0; i < requests; i++) {
			allowed += (send(method, uri, visitor, null).getStatus() == 200) ? 1 : 0;
		}
		return allowed;
	}

	private MockHttpServletResponse send(String method, String uri, String visitor, String authorization)
			throws Exception {
		var request = new MockHttpServletRequest(method, uri);
		request.addHeader("X-Real-IP", visitor);
		if (authorization != null) {
			request.addHeader("Authorization", authorization);
		}
		var response = new MockHttpServletResponse();
		filter.doFilter(request, response, (req, res) -> response.setStatus(answer));
		return response;
	}

}
