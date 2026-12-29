package com.webhookrelay.source;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.webhookrelay.settings.InvalidSettingException;

@Configuration(proxyBeanMethods = false)
class OutboundAddressConfig {

	/** Public addresses, plus any exceptions listed in RELAY_ALLOWED_PRIVATE_ADDRESSES (empty by default). */
	@Bean
	InetAddressFilter allowedAddresses(@Value("${relay.allowed-private-addresses:}") String[] exceptions) {
		try {
			return InetAddressFilter.externalAddresses().or(exceptions);
		}
		catch (IllegalArgumentException ex) {
			throw new InvalidSettingException(
					"RELAY_ALLOWED_PRIVATE_ADDRESSES must be empty or a list such as 172.30.0.0/16,127.0.0.1");
		}
	}

}
