package com.webhookrelay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.webhookrelay.security.SecurityConfig;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SecurityTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void healthIsPublicAndHidesDetails() {
		var response = mvc.get().uri("/actuator/health").exchange();
		assertThat(response).hasStatusOk();
		assertThat(response).bodyJson().extractingPath("$.status").isEqualTo("UP");
		assertThat(response).bodyJson().doesNotHavePath("$.components");
	}

	@Test
	void apiWithoutCredentialsIsAProblemWithoutABrowserLoginPrompt() {
		var response = mvc.get().uri("/api/anything").exchange();
		assertThat(response).hasStatus(401).hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
		assertThat(response).bodyJson().extractingPath("$.status").isEqualTo(401);
		// With this header a browser would store the credentials and attach them to cross-site requests.
		assertThat(response).doesNotContainHeader(HttpHeaders.WWW_AUTHENTICATE);
	}

	@Test
	void viewingAndReplayNeedALoginUnlessDemoModeIsOn() {
		assertThat(mvc.get().uri("/api/events")).hasStatus(401);
		assertThat(mvc.post().uri("/api/deliveries/00000000-0000-0000-0000-000000000001/replay")).hasStatus(401);
	}

	@Test
	void wrongPasswordIsRejected() {
		assertThat(mvc.get().uri("/api/anything").with(httpBasic("admin", "wrong"))).hasStatus(401)
			.hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

	@Test
	void adminReachesTheApiAndUnknownPathsAreProblems() {
		assertThat(mvc.get().uri("/api/anything").with(httpBasic("admin", "test-only-password"))).hasStatus(404)
			.hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

	@Test
	void adminCanPostWithoutACsrfToken() {
		assertThat(mvc.post().uri("/api/anything").with(httpBasic("admin", "test-only-password"))).hasStatus(404);
	}

	@Test
	void otherActuatorEndpointsAreClosed() {
		assertThat(mvc.get().uri("/actuator/env")).hasStatus(401);
	}

	@Test
	void shortAdminPasswordStopsStartup() {
		assertThatIllegalArgumentException().isThrownBy(() -> new SecurityConfig().adminUser("admin", ""))
			.withMessageContaining("RELAY_ADMIN_PASSWORD");
	}

	@Test
	void adminPasswordTooLongForBcryptStopsStartupWithAClearMessage() {
		String longest = "\u00e9".repeat(36); // 72 bytes in UTF-8
		assertThatNoException().isThrownBy(() -> new SecurityConfig().adminUser("admin", longest));
		assertThatIllegalArgumentException().isThrownBy(() -> new SecurityConfig().adminUser("admin", longest + "x"))
			.withMessageContaining("RELAY_ADMIN_PASSWORD")
			.withMessageContaining("72 bytes");
	}

}
