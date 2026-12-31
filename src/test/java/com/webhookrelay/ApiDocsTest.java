package com.webhookrelay;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ApiDocsTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void docsCoverEveryEndpoint() {
		assertThat(mvc.get().uri("/v3/api-docs")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.paths")
			.asMap()
			.containsOnlyKeys("/ingest/{sourceId}", "/api/sources", "/api/sources/{sourceId}/destinations",
						"/api/sources/{sourceId}/destinations/{destinationId}",
						"/api/sources/{sourceId}/destinations/{destinationId}/secret", "/api/sources/{sourceId}/secret",
					"/api/events", "/api/events/{id}", "/api/deliveries", "/api/deliveries/{id}/replay", "/api/stats");
	}

	@Test
	void docsExplainHowToSendAnEvent() {
		var docs = mvc.get().uri("/v3/api-docs").exchange();
		assertThat(docs).bodyJson()
			.extractingPath("$.paths['/ingest/{sourceId}'].post.responses")
			.asMap()
			.containsKeys("202", "400", "401", "409", "413");
		assertThat(docs).bodyJson()
			.extractingPath("$.paths['/ingest/{sourceId}'].post.requestBody.content")
			.asMap()
			.containsKey("*/*");
		assertThat(docs).bodyJson()
			.extractingPath("$.paths['/ingest/{sourceId}'].post.parameters[?(@.in == 'header')].required")
			.asArray()
			.containsExactly(true, true, true);
	}

}
