package com.webhookrelay.security;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps a public demo within a small budget. Runs before the login check, because checking a password is slow on
 * purpose. The counts are in memory, so they start again when the application does.
 */
// ponytail: one lock and one instance, and a visitor with many IPv6 addresses is only stopped by the shared limits.
// Move the limits to a proxy if the demo ever needs more.
@Component
@ConditionalOnBooleanProperty("relay.demo")
@Order(Ordered.HIGHEST_PRECEDENCE)
class RateLimitFilter extends OncePerRequestFilter {

	private enum Limit {

		/** An open dashboard needs up to 60 a minute. */
		VIEW(240, 1200, Integer.MAX_VALUE),

		/** Swagger UI is the largest download. */
		DOCS(40, 200, 3000),

		/** Everything that is not a GET, such as a replay. Each one adds rows to the database until the next reset. */
		CHANGE(20, 60, 1000),

		INGEST(60, 300, Integer.MAX_VALUE),

		WRONG_PASSWORD(10, 30, Integer.MAX_VALUE);

		private final int visitorPerMinute;

		private final int allPerMinute;

		private final int allPerDay;

		Limit(int visitorPerMinute, int allPerMinute, int allPerDay) {
			this.visitorPerMinute = visitorPerMinute;
			this.allPerMinute = allPerMinute;
			this.allPerDay = allPerDay;
		}

	}

	/** Asked by the platform all the time. It is cheap, and refusing it would get the application restarted. */
	private static final String HEALTH_CHECK = "/actuator/health/liveness";

	private final JsonMapper json;

	private final InstantSource clock;

	private final Map<String, Integer> minuteCounts = new HashMap<>();

	private final Map<Limit, Integer> dayCounts = new HashMap<>();

	private Instant minute = Instant.EPOCH;

	private Instant day = Instant.EPOCH;

	@Autowired
	RateLimitFilter(JsonMapper json) {
		this(json, InstantSource.system());
	}

	RateLimitFilter(JsonMapper json, InstantSource clock) {
		this.json = json;
		this.clock = clock;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String visitor = visitor(request);
		Limit limit = limitFor(request);
		// Senders may use this header for themselves, and the relay does not read it there.
		boolean login = limit != Limit.INGEST && request.getHeader(HttpHeaders.AUTHORIZATION) != null;
		if (!login && request.getRequestURI().equals(HEALTH_CHECK)) {
			chain.doFilter(request, response);
			return;
		}
		if (!take(limit, visitor, response) || (login && !take(Limit.WRONG_PASSWORD, visitor, response))) {
			return;
		}
		chain.doFilter(request, response);
		if (login && response.getStatus() != HttpStatus.UNAUTHORIZED.value()) {
			giveBack(Limit.WRONG_PASSWORD, visitor);
		}
	}

	private static Limit limitFor(HttpServletRequest request) {
		String path = UriUtils.decode(request.getRequestURI(), UTF_8);
		if (path.startsWith("/ingest/")) {
			return Limit.INGEST;
		}
		if (!request.getMethod().equals("GET")) {
			return Limit.CHANGE;
		}
		return (path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs")) ? Limit.DOCS : Limit.VIEW;
	}

	/** Railway puts the visitor's address in X-Real-IP. If it could be faked, the shared limits would still hold. */
	private static String visitor(HttpServletRequest request) {
		String address = request.getHeader("X-Real-IP");
		return (address != null && address.matches("[0-9a-fA-F.:]{2,45}")) ? address : request.getRemoteAddr();
	}

	/** Counts the request, or answers 429 and returns false. */
	private boolean take(Limit limit, String visitor, HttpServletResponse response) throws IOException {
		long wait = secondsToWait(limit, visitor);
		if (wait == 0) {
			return true;
		}
		response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(wait));
		SecurityConfig.writeProblem(response, json, HttpStatus.TOO_MANY_REQUESTS,
				"Too many requests to this demo. Try again in " + ((wait > 60) ? "a few hours" : wait + " seconds"));
		return false;
	}

	/** Refused requests are not added to the shared counts, so one visitor cannot use up the limit of the others. */
	private synchronized long secondsToWait(Limit limit, String visitor) {
		Instant now = clock.instant();
		if (!now.truncatedTo(ChronoUnit.MINUTES).equals(minute)) {
			minute = now.truncatedTo(ChronoUnit.MINUTES);
			minuteCounts.clear();
		}
		if (!now.truncatedTo(ChronoUnit.DAYS).equals(day)) {
			day = now.truncatedTo(ChronoUnit.DAYS);
			dayCounts.clear();
		}
		if (dayCounts.getOrDefault(limit, 0) >= limit.allPerDay) {
			return secondsUntil(day.plus(1, ChronoUnit.DAYS), now);
		}
		if (minuteCounts.getOrDefault(limit.name(), 0) >= limit.allPerMinute
				|| minuteCounts.getOrDefault(limit + visitor, 0) >= limit.visitorPerMinute) {
			return secondsUntil(minute.plus(1, ChronoUnit.MINUTES), now);
		}
		dayCounts.merge(limit, 1, Integer::sum);
		minuteCounts.merge(limit.name(), 1, Integer::sum);
		minuteCounts.merge(limit + visitor, 1, Integer::sum);
		return 0;
	}

	private static long secondsUntil(Instant end, Instant now) {
		return Math.max(1, Duration.between(now, end).toSeconds());
	}

	private synchronized void giveBack(Limit limit, String visitor) {
		dayCounts.computeIfPresent(limit, (key, count) -> count - 1);
		minuteCounts.computeIfPresent(limit.name(), (key, count) -> count - 1);
		minuteCounts.computeIfPresent(limit + visitor, (key, count) -> count - 1);
	}

}
