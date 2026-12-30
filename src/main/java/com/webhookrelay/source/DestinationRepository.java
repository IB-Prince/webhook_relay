package com.webhookrelay.source;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface DestinationRepository extends JpaRepository<Destination, UUID> {

	Optional<Destination> findByIdAndSourceId(UUID id, UUID sourceId);

	List<Destination> findBySourceIdOrderByCreatedAt(UUID sourceId);

}
