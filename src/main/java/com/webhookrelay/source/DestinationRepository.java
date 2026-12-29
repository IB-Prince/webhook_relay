package com.webhookrelay.source;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface DestinationRepository extends JpaRepository<Destination, UUID> {

	List<Destination> findBySourceIdOrderByCreatedAt(UUID sourceId);

}
