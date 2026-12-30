package com.webhookrelay.delivery;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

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

	private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

	private final DeliveryQueue queue;

	private final WebhookSender sender;

	private final SourceSecrets secrets;

	private final Duration retryBaseDelay;

	private final Semaphore freeSlots = new Semaphore(WebhookSender.MAX_CONCURRENT);

	private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

	private volatile boolean stopping;

	DeliveryWorker(DeliveryQueue queue, WebhookSender sender, SourceSecrets secrets,
			@Value("${relay.retry-base-delay:30s}") Duration retryBaseDelay) {
		this.queue = queue;
		this.sender = sender;
		this.secrets = secrets;
		this.retryBaseDelay = retryBaseDelay;
	}

	/** Claims until nothing is due. A slot is reserved first, so a lease never runs while its delivery waits. */
	@Scheduled(fixedDelayString = "${relay.worker.poll-interval:1s}")
	void deliverDue() throws InterruptedException {
		while (!stopping) {
			freeSlots.acquire();
			Optional<ClaimedDelivery> delivery = Optional.empty();
			try {
				delivery = queue.claim();
			}
			finally {
				if (delivery.isEmpty()) {
					freeSlots.release();
				}
			}
			if (delivery.isEmpty()) {
				return;
			}
			ClaimedDelivery claimed = delivery.get();
			threads.execute(() -> {
				try {
					deliver(claimed);
				}
				catch (RuntimeException ex) {
					log.error("Could not save the result of delivery {}; it will be sent again", claimed.id(), ex);
				}
				finally {
					freeSlots.release();
				}
			});
		}
	}

	@Scheduled(fixedDelayString = "5s")
	void recoverAbandoned() {
		int recovered = queue.recoverExpired();
		if (recovered > 0) {
			log.warn("Recovered {} deliveries from a worker that stopped", recovered);
		}
	}

	private void deliver(ClaimedDelivery delivery) {
		WebhookSender.Result result;
		try {
			byte[] key = secrets.find(delivery.sourceId()).orElseThrow();
			result = sender.send(delivery.url(), delivery.externalId(), delivery.contentType(), delivery.body(), key);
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
	}

	/** Lets running requests finish. Anything cut off is recovered when its lease expires. */
	@PreDestroy
	void stop() throws InterruptedException {
		stopping = true;
		threads.shutdown();
		if (!threads.awaitTermination(20, TimeUnit.SECONDS)) {
			log.warn("Stopped before every delivery finished; they will be sent again");
		}
	}

}
