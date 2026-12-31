package com.webhookrelay.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

import com.webhookrelay.settings.InvalidSettingException;

import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

	/** Events are protected by their signature. Without a login here, a sender's own Authorization header is ignored. */
	@Bean
	@Order(1)
	SecurityFilterChain ingestFilterChain(HttpSecurity http, JsonMapper json) {
		return http.securityMatcher("/ingest/**")
			.csrf(AbstractHttpConfigurer::disable)
			.sessionManagement((session) -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.exceptionHandling((errors) -> errors.authenticationEntryPoint(unauthorized(json)))
			.authorizeHttpRequests((requests) -> requests.requestMatchers(HttpMethod.POST, "/ingest/*")
				.permitAll()
				.anyRequest()
				.denyAll())
			.build();
	}

	/** In demo mode, visitors without a login can view everything and replay. All other changes still need the admin. */
	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, JsonMapper json,
			@Value("${relay.demo:false}") boolean demo) {
		AuthenticationEntryPoint unauthorized = unauthorized(json);
		return http.csrf(AbstractHttpConfigurer::disable)
			.sessionManagement((session) -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.httpBasic((basic) -> basic.authenticationEntryPoint(unauthorized))
			.exceptionHandling((errors) -> errors.authenticationEntryPoint(unauthorized)
				.accessDeniedHandler((request, response, ex) -> writeProblem(response, json, HttpStatus.FORBIDDEN,
						"Access is denied")))
			.authorizeHttpRequests((requests) -> {
				requests.dispatcherTypeMatchers(DispatcherType.ERROR)
					.permitAll()
					.requestMatchers("/actuator/health/**")
					.permitAll()
					.requestMatchers(HttpMethod.GET, "/", "/index.html", "/dashboard.js", "/dashboard.css")
					.permitAll()
					.requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**")
					.permitAll();
				if (demo) {
					requests.requestMatchers(HttpMethod.GET, "/api/**")
						.permitAll()
						.requestMatchers(HttpMethod.POST, "/api/deliveries/*/replay")
						.permitAll();
				}
				requests.requestMatchers("/api/**").authenticated().anyRequest().denyAll();
			})
			.build();
	}

	@Bean
	public UserDetailsService adminUser(@Value("${relay.admin.username}") String username,
			@Value("${relay.admin.password:}") String password) {
		if (password.length() < 12) {
			throw new InvalidSettingException("RELAY_ADMIN_PASSWORD must have at least 12 characters, but it has "
					+ password.length() + ".");
		}
		int bytes = password.getBytes(StandardCharsets.UTF_8).length;
		if (bytes > 72) { // the limit of bcrypt
			throw new InvalidSettingException("RELAY_ADMIN_PASSWORD must have at most 72 bytes, but it has " + bytes + ".");
		}
		var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
		return new InMemoryUserDetailsManager(
				User.withUsername(username).password(encoder.encode(password)).roles("ADMIN").build());
	}

	/** No WWW-Authenticate header, so browsers never store the credentials. That is why CSRF protection can be off. */
	private static AuthenticationEntryPoint unauthorized(JsonMapper json) {
		return (request, response, ex) -> writeProblem(response, json, HttpStatus.UNAUTHORIZED,
				"Valid admin credentials are required");
	}

	private static void writeProblem(HttpServletResponse response, JsonMapper json, HttpStatus status, String detail)
			throws IOException {
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		json.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(status, detail));
	}

}
