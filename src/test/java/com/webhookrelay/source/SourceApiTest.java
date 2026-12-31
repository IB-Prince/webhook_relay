package com.webhookrelay.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;

import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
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

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SourceApiTest {

	// A public address written as a number, so the tests never need DNS.
	private static final String PUBLIC_URL = "https://93.184.215.14/hook";

	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcClient jdbc;

	@Test
	void secretIsShownOnceAndStoredEncrypted() throws Exception {
		String name = uniqueName();
		var created = createSource(name);
		assertThat(created).hasStatus(201);
		String secret = read(created, "$.signingSecret");
		assertThat(secret).startsWith("whsec_");
		byte[] key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
		assertThat(key).hasSize(32);

		byte[] stored = jdbc.sql("SELECT signing_secret FROM source WHERE name = ?")
			.param(name)
			.query(byte[].class)
			.single();
		assertThat(stored).isNotEmpty();
		assertThat(new String(stored, "ISO-8859-1")).doesNotContain(new String(key, "ISO-8859-1"));

		var list = get("/api/sources");
		assertThat(list).hasStatusOk();
		assertThat(list.getResponse().getContentAsString()).contains(name).doesNotContain(secret, "signingSecret");
	}

	@Test
	void sourceNameMustBeUnique() {
		String name = uniqueName();
		createSource(name);
		assertProblem(createSource(name), 409);
	}

	@Test
	void blankNameIsAProblemThatNamesTheField() {
		var response = createSource(" ");
		assertProblem(response, 400);
		assertThat(response).bodyJson().hasPath("$.errors.name");
	}

	@Test
	void destinationIsCreatedAndListed() throws Exception {
		String id = read(createSource(uniqueName()), "$.id");
		assertThat(addDestination(id, PUBLIC_URL)).hasStatus(201);
		assertThat(get("/api/sources/" + id + "/destinations")).hasStatusOk()
			.bodyJson()
			.extractingPath("$[0].url")
			.isEqualTo(PUBLIC_URL);
		assertProblem(addDestination(id, PUBLIC_URL), 409);
	}

	@Test
	void destinationCanBeDisabledAndEnabledAgain() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		String destination = read(addDestination(source, PUBLIC_URL), "$.id");
		for (boolean enabled : new boolean[] { false, true }) {
			assertThat(setEnabled(source, destination, "{\"enabled\": " + enabled + "}")).hasStatusOk()
				.bodyJson()
				.extractingPath("$.enabled")
				.isEqualTo(enabled);
			assertThat(get("/api/sources/" + source + "/destinations")).bodyJson()
				.extractingPath("$[0].enabled")
				.isEqualTo(enabled);
		}
	}

	@Test
	void destinationIsFoundOnlyUnderItsOwnSource() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		String other = read(createSource(uniqueName()), "$.id");
		String destination = read(addDestination(source, PUBLIC_URL), "$.id");
		assertProblem(setEnabled(other, destination, "{\"enabled\": false}"), 404);
		assertThat(get("/api/sources/" + source + "/destinations")).bodyJson()
			.extractingPath("$[0].enabled")
			.isEqualTo(true);
	}

	@Test
	void enabledMustBeGiven() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		var response = setEnabled(source, read(addDestination(source, PUBLIC_URL), "$.id"), "{}");
		assertProblem(response, 400);
		assertThat(response).bodyJson().hasPath("$.errors.enabled");
	}

	@Test
	void destinationHasItsOwnSecretThatCanBeReplaced() throws Exception {
		var source = createSource(uniqueName());
		String id = read(source, "$.id");
		var created = addDestination(id, PUBLIC_URL);
		String path = "/api/sources/" + id + "/destinations/" + read(created, "$.id") + "/secret";
		var replaced = post(path, "");
		assertThat(replaced).hasStatusOk();
		String first = read(created, "$.signingSecret");
		String second = read(replaced, "$.signingSecret");
		assertThat(List.of(read(source, "$.signingSecret"), first, second)).doesNotHaveDuplicates()
			.allMatch((secret) -> secret.startsWith("whsec_"));
		assertThat(get("/api/sources/" + id + "/destinations").getResponse().getContentAsString())
			.doesNotContain("signingSecret", "whsec_");
	}

	@Test
	void secretOfAnotherSourcesDestinationIsNotFound() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		String other = read(createSource(uniqueName()), "$.id");
		String destination = read(addDestination(source, PUBLIC_URL), "$.id");
		assertProblem(post("/api/sources/" + other + "/destinations/" + destination + "/secret", ""), 404);
	}

	@Test
	void secretOfAnUnknownSourceIsNotFound() {
		assertProblem(post("/api/sources/" + UUID.randomUUID() + "/secret", ""), 404);
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://localhost/x", "http://127.0.0.1/x", "http://10.0.0.5/x", "http://172.16.0.1/x",
			"http://192.168.1.1/x", "http://169.254.169.254/latest/meta-data", "http://100.64.0.1/x",
			"http://0.0.0.0/x", "http://[::1]/x", "http://[fd00::1]/x", "http://[fe80::1]/x",
			"http://[::ffff:127.0.0.1]/x", "http://[::ffff:10.0.0.5]/x", "http://2130706433/x", "http://127.1/x" })
	void privateAddressIsRejected(String url) throws Exception {
		assertProblem(addDestination(read(createSource(uniqueName()), "$.id"), url), 422);
	}

	@ParameterizedTest
	@ValueSource(strings = { "ftp://93.184.215.14/x", "file:///etc/passwd", "not a url", "/relative",
			"https://user:pass@93.184.215.14/x", "https://does-not-exist.invalid/x" })
	void unusableUrlIsRejected(String url) throws Exception {
		assertProblem(addDestination(read(createSource(uniqueName()), "$.id"), url), 422);
	}

	@Test
	void nonAsciiUrlIsRejectedWhateverItsLength() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		var random = new Random(1); // varied characters, because PostgreSQL compresses repeated ones
		String longPath = random.ints(2000, 0x4E00, 0x9FA5)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
		for (String path : List.of("caf\u00e9", longPath)) {
			var response = addDestination(source, "https://93.184.215.14/" + path);
			assertProblem(response, 422);
			assertThat(response).bodyJson().extractingPath("$.detail").asString().contains("percent-encoded");
		}
	}

	@Test
	void theLongestAllowedUrlIsAccepted() throws Exception {
		String source = read(createSource(uniqueName()), "$.id");
		String start = "https://93.184.215.14/";
		String path = new Random(1).ints(2048 - start.length(), 'a', 'z' + 1)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
		assertThat(addDestination(source, start + path)).hasStatus(201);
	}

	@Test
	void destinationsOfAnUnknownSourceAreNotFound() {
		String unknown = UUID.randomUUID().toString();
		assertProblem(addDestination(unknown, PUBLIC_URL), 404);
		assertProblem(get("/api/sources/" + unknown + "/destinations"), 404);
	}

	@Test
	void sourcesNeedAdminCredentials() {
		assertThat(mvc.get().uri("/api/sources")).hasStatus(401);
		String source = "/api/sources/" + UUID.randomUUID();
		assertThat(mvc.post().uri(source + "/secret")).hasStatus(401);
		assertThat(mvc.post().uri(source + "/destinations/" + UUID.randomUUID() + "/secret")).hasStatus(401);
		assertThat(mvc.patch().uri(source + "/destinations/" + UUID.randomUUID())).hasStatus(401);
	}

	private MvcTestResult createSource(String name) {
		return post("/api/sources", "{\"name\": \"" + name + "\"}");
	}

	private MvcTestResult addDestination(String sourceId, String url) {
		return post("/api/sources/" + sourceId + "/destinations", "{\"url\": \"" + url + "\"}");
	}

	private MvcTestResult setEnabled(String sourceId, String destinationId, String json) {
		return mvc.patch()
			.uri("/api/sources/" + sourceId + "/destinations/" + destinationId)
			.with(httpBasic("admin", "test-only-password"))
			.contentType(MediaType.APPLICATION_JSON)
			.content(json)
			.exchange();
	}

	private MvcTestResult post(String path, String json) {
		return mvc.post()
			.uri(path)
			.with(httpBasic("admin", "test-only-password"))
			.contentType(MediaType.APPLICATION_JSON)
			.content(json)
			.exchange();
	}

	private MvcTestResult get(String path) {
		return mvc.get().uri(path).with(httpBasic("admin", "test-only-password")).exchange();
	}

	private static void assertProblem(MvcTestResult response, int status) {
		assertThat(response).hasStatus(status).hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
	}

	private static String read(MvcTestResult response, String path) throws Exception {
		return JsonPath.read(response.getResponse().getContentAsString(), path);
	}

	private static String uniqueName() {
		return "source-" + UUID.randomUUID();
	}

}
