package com.webhookrelay.delivery;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

final class RetryPolicy {

	private static final Duration LONGEST = Duration.ofHours(6);

	private RetryPolicy() {
	}

	/** Four times longer after each failure, up to 6 hours, then randomly shortened by up to half. */
	static Duration delayAfter(int failedAttempts, Duration base) {
		long backoff = Math.min(base.toMillis() << (2 * (failedAttempts - 1)), LONGEST.toMillis());
		return Duration.ofMillis(ThreadLocalRandom.current().nextLong(backoff / 2, backoff + 1));
	}

}
