package com.webhookrelay.source;

import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OutboundAddressConfig {

	/** Spring Boot also applies this bean to every HTTP client it configures. */
	@Bean
	InetAddressFilter publicAddressesOnly() {
		return InetAddressFilter.externalAddresses();
	}

}
