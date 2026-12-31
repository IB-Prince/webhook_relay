package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RetryBaseDelayTest {

	record Setting(@Value(DeliveryWorker.RETRY_BASE_DELAY) String value) {
	}

	/** In demo mode a dead letter has to appear in about a minute, not in hours. */
	@ParameterizedTest
	@CsvSource({ "other=1, 30s", "relay.demo=false, 30s", "relay.demo=true, 10ms" })
	void demoModeRetriesFaster(String property, String expected) {
		var runner = new ApplicationContextRunner().withBean(Setting.class).withPropertyValues(property);
		runner.run((context) -> assertThat(context.getBean(Setting.class).value()).isEqualTo(expected));
		runner.withPropertyValues("relay.retry-base-delay=5s")
			.run((context) -> assertThat(context.getBean(Setting.class).value()).isEqualTo("5s"));
	}

}
