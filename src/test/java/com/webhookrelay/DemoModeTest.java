package com.webhookrelay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** What a visitor without a login can do when RELAY_DEMO is true. SecurityTest covers the normal mode. */
@SpringBootTest(properties = "relay.demo=true")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DemoModeTest {

	private static final String ID = "00000000-0000-0000-0000-000000000001";

	@Autowired
	MockMvcTester mvc;

	@ParameterizedTest
	@ValueSource(strings = { "/api/stats", "/api/events", "/api/deliveries?status=DEAD", "/api/sources" })
	void visitorCanView(String uri) {
		assertThat(mvc.get().uri(uri)).hasStatusOk();
	}

	@Test
	void visitorCanReplay() {
		// 404 comes from the controller, so the request was let through.
		assertThat(mvc.post().uri("/api/deliveries/" + ID + "/replay")).hasStatus(404);
	}

	@ParameterizedTest
	@CsvSource({ "POST, /api/sources", "POST, /api/sources/" + ID + "/secret",
			"POST, /api/sources/" + ID + "/destinations", "PATCH, /api/sources/" + ID + "/destinations/" + ID,
			"POST, /api/sources/" + ID + "/destinations/" + ID + "/secret", "DELETE, /api/events/" + ID })
	void visitorCannotChangeAnythingElse(String method, String uri) {
		assertThat(mvc.method(HttpMethod.valueOf(method))
			.uri(uri)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"name\":\"x\",\"url\":\"https://example.com\",\"enabled\":false}")).hasStatus(401)
			.hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

	/** Runs before the login check, so guessing passwords cannot use up the processor. */
	@Test
	void wrongPasswordsAreLimited() {
		for (int i = 0; i < 10; i++) {
			assertThat(guessPassword()).hasStatus(401);
		}
		assertThat(guessPassword()).hasStatus(429).hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

	private MvcTestResult guessPassword() {
		return mvc.get().uri("/api/events").header("X-Real-IP", "203.0.113.9").with(httpBasic("admin", "wrong")).exchange();
	}

	@Test
	void adminCanStillMakeChanges() {
		assertThat(mvc.post()
			.uri("/api/sources")
			.with(httpBasic("admin", "test-only-password"))
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"name\":\"made in demo mode\"}")).hasStatus(201);
	}

}
