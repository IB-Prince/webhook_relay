package com.webhookrelay.delivery;

import java.util.UUID;

/** A delivery held under a lease. Only the holder of the current lease token may finish it. */
record ClaimedDelivery(UUID id, UUID leaseToken, int run, int attemptCount, UUID destinationId, UUID sourceId, String url,
		String externalId, String contentType, String contentEncoding, byte[] body) {
}
