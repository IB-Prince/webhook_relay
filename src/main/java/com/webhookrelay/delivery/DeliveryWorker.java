package com.webhookrelay.delivery;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.webhookrelay.source.SourceSecrets;

/** Moves deliveries from the queue to their destinations. Several instances can run against one database. */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "relay.worker.enabled", matchIfMissing = true)
class DeliveryWorker {

	/** Stays well below the number of slots, so one hanging destination cannot take them all. */
	static final int MAX_PER_DESTINATION = 3;

	/** Eight attempts take hours. In a public demo they take about a minute, so visitors see a dead letter. */
	static final String RETRY_BASE_DELAY = "${relay.retry-base-delay:#{${relay.demo:false} ? '10ms' : '30s'}}";

	private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

	private final DeliveryQueue queue;

	private final WebhookSender sender;

	private final SourceSecrets secrets;

	private final Duration retryBaseDelay;

	private final Semaphore freeSlots = new Semaphore(WebhookSender.MAX_CONCURRENT);

	/** Requests running now, by destination. Only the claiming thread adds to it. */
	private final Map<UUID, Integer> running = new ConcurrentHashMap<>();

	private final Semaphore finished = new Semaphore(0);

	private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

	private volatile boolean stopping;

	DeliveryWorker(DeliveryQueue queue, WebhookSender sender, SourceSecrets secrets,
			@Value(RETRY_BASE_DELAY) Duration retryBaseDelay) {
		this.queue = queue;
		this.sender = sender;
		this.secrets = secrets;
		this.retryBaseDelay = retryBaseDelay;
	}

	/**
	 * Claims until nothing is due. A slot is reserved first, so a lease never runs while its delivery waits. While a
	 * destination is at its limit, more of its deliveries may be due, so we look again as soon as a request finishes.
	 */
	@Scheduled(fixedDelayString = "${relay.worker.poll-interval:1s}")
	void deliverDue() throws InterruptedException {
		while (!stopping) {
			freeSlots.acquire();
			if (stopping) {
				freeSlots.release();
				return;
			}
			finished.drainPermits();
			Set<UUID> full = fullDestinations();
			Optional<ClaimedDelivery> delivery = Optional.empty();
			try {
				delivery = queue.claim(full);
			}
			finally {
				if (delivery.isEmpty()) {
					freeSlots.release();
				}
			}
			if (delivery.isEmpty()) {
				if (full.isEmpty()) {
					return;
				}
				finished.tryAcquire(1, TimeUnit.SECONDS);
				continue;
			}
			ClaimedDelivery claimed = delivery.get();
			running.merge(claimed.destinationId(), 1, Integer::sum);
			threads.execute(() -> {
				try {
					deliver(claimed);
				}
				catch (RuntimeException ex) {
					log.error("Could not save the result of delivery {}; it will be sent again", claimed.id(), ex);
				}
				finally {
					running.computeIfPresent(claimed.destinationId(), (id, count) -> (count > 1) ? count - 1 : null);
					freeSlots.release();
					finished.release();
				}
			});
		}
	}

	private Set<UUID> fullDestinations() {
		return running.entrySet()
			.stream()
			.filter((entry) -> entry.getValue() >= MAX_PER_DESTINATION)
			.map(Map.Entry::getKey)
			.collect(Collectors.toSet());
	}

	@Scheduled(fixedDelayString = "5s")
	void recoverAbandoned() {
		var recovered = queue.recoverExpired();
		if (!recovered.isEmpty()) {
			log.warn("Recovered {} deliveries from a worker that stopped", recovered.size());
		}
		recovered.stream()
			.filter(DeliveryQueue.Recovered::dead)
			.forEach((delivery) -> logDeadLetter(delivery.id(), delivery.externalId()));
	}

	private void deliver(ClaimedDelivery delivery) {
		WebhookSender.Result result;
		try {
			byte[] key = secrets.findForDestination(delivery.destinationId()).orElseThrow();
			result = sender.send(delivery.url(), delivery.externalId(), delivery.contentType(),
					delivery.contentEncoding(), delivery.body(), key);
		}
		catch (RuntimeException ex) {
			// Our fault, for example a wrong encryption key, so it must not push a good event towards the dead letters.
			log.error("Could not prepare delivery {}; it will be tried again", delivery.id(), ex);
			queue.release(delivery, "Internal error: see the server log", RetryPolicy.delayAfter(1, retryBaseDelay));
			return;
		}
		boolean saved = (result.error() == null) ? queue.succeed(delivery, result.httpStatus())
				: queue.fail(delivery, result.httpStatus(), result.error(),
						RetryPolicy.delayAfter(delivery.attemptCount(), retryBaseDelay));
		log.atInfo()
			.addKeyValue("deliveryId", delivery.id())
			.addKeyValue("attempt", delivery.attemptCount())
			.addKeyValue("httpStatus", result.httpStatus())
			.addKeyValue("error", result.error())
			.log(saved ? "Delivery attempt finished" : "Late result ignored: the lease was lost");
		if (saved && result.error() != null && delivery.attemptCount() >= DeliveryQueue.MAX_ATTEMPTS) {
			logDeadLetter(delivery.id(), delivery.externalId());
		}
	}

	private static void logDeadLetter(UUID deliveryId, String webhookId) {
		log.atWarn()
			.addKeyValue("deliveryId", deliveryId)
			.addKeyValue("webhookId", webhookId)
			.log("Delivery is now a dead letter: it will not be sent again unless it is replayed");
	}

	/**
	 * Lets running requests finish. A claim holds a slot too, so having every slot means nothing is claimed or running.
	 * Anything cut off is recovered when its lease expires.
	 */
	@PreDestroy
	void stop() throws InterruptedException {
		stopping = true;
		if (!freeSlots.tryAcquire(WebhookSender.MAX_CONCURRENT, 20, TimeUnit.SECONDS)) {
			log.warn("Stopped before every delivery finished; they will be sent again");
			return;
		}
		freeSlots.release(WebhookSender.MAX_CONCURRENT); // wakes a claim loop that waits for a slot, so it can end
	}

}
