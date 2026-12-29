package com.webhookrelay.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@ExtendWith(OutputCaptureExtension.class)
class InvalidSettingTest {

	@Test
	void startupFailureIsOneClearMessageWithoutAStackTrace(CapturedOutput output) {
		assertThatThrownBy(
				() -> new SpringApplicationBuilder(BrokenConfig.class).web(WebApplicationType.NONE).run())
			.hasRootCauseInstanceOf(InvalidSettingException.class);
		assertThat(output).contains("APPLICATION FAILED TO START", "SOME_SETTING is too short", ".env")
			.doesNotContain("stack_trace", "BeanCreationException");
	}

	@Configuration(proxyBeanMethods = false)
	static class BrokenConfig {

		@Bean
		String broken() {
			throw new InvalidSettingException("SOME_SETTING is too short");
		}

	}

}
