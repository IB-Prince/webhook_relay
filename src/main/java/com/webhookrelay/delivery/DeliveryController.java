package com.webhookrelay.delivery;

import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.webhookrelay.delivery.DeliveryViews.DeliverySummary;
import com.webhookrelay.delivery.DeliveryViews.EventDetail;
import com.webhookrelay.delivery.DeliveryViews.EventSummary;
import com.webhookrelay.delivery.DeliveryViews.Page;
import com.webhookrelay.delivery.DeliveryViews.Stats;
import com.webhookrelay.delivery.DeliveryViews.Status;

@RestController
@RequestMapping("/api")
@SecurityRequirement(name = "admin")
class DeliveryController {

	private final DeliveryViews views;

	private final DeliveryQueue queue;

	DeliveryController(DeliveryViews views, DeliveryQueue queue) {
		this.views = views;
		this.queue = queue;
	}

	@GetMapping("/stats")
	@Operation(summary = "Show whether deliveries are failing or piling up",
			description = "dead: dead letters. waiting: deliveries waiting for an attempt. oldestOverdueSeconds: how long the "
					+ "oldest one has been due, ignoring disabled destinations.")
	Stats stats() {
		return views.stats();
	}

	@GetMapping("/events")
	@Operation(summary = "List events, newest first")
	Page<EventSummary> events(@RequestParam(defaultValue = "0") @Min(0) @Max(100_000) int page,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int size) {
		return views.events(page, size);
	}

	@GetMapping("/events/{id}")
	@Operation(summary = "Show an event with its deliveries and every attempt")
	EventDetail event(@PathVariable UUID id) {
		return views.event(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found"));
	}

	@GetMapping("/deliveries")
	@Operation(summary = "List deliveries", description = "Use status=DEAD for the dead-letter list.")
	Page<DeliverySummary> deliveries(@RequestParam(required = false) Status status,
			@RequestParam(defaultValue = "0") @Min(0) @Max(100_000) int page,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int size) {
		return views.deliveries(status, page, size);
	}

	@PostMapping("/deliveries/{id}/replay")
	@ResponseStatus(HttpStatus.ACCEPTED)
	@Operation(summary = "Send a finished delivery again",
			description = "Starts a new run of up to 8 attempts with the same webhook-id. Earlier attempts are kept.")
	void replay(@PathVariable UUID id) {
		if (queue.replay(id)) {
			return;
		}
		if (!views.deliveryExists(id)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Delivery not found");
		}
		throw new ResponseStatusException(HttpStatus.CONFLICT, "This delivery is already waiting or being sent");
	}

}
