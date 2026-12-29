package com.webhookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RetryPolicyTest {

	private static final Duration BASE = Duration.ofSeconds(30);

	@ParameterizedTest
	@CsvSource({ "1,PT30S", "2,PT2M", "3,PT8M", "4,PT32M", "5,PT2H8M", "6,PT6H", "7,PT6H" })
	void waitIsBetweenHalfAndAllOfTheBackoff(int failedAttempts, Duration longest) {
		for (int i = 0; i < 1000; i++) {
			assertThat(RetryPolicy.delayAfter(failedAttempts, BASE)).isBetween(longest.dividedBy(2), longest);
		}
	}

	@Test
	void waitsAreRandomSoRetriesDoNotArriveTogether() {
		assertThat(IntStream.range(0, 100).mapToObj((i) -> RetryPolicy.delayAfter(3, BASE)).distinct().count())
			.isGreaterThan(50);
	}

}
