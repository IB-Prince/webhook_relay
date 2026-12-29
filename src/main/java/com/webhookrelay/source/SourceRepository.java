package com.webhookrelay.source;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface SourceRepository extends JpaRepository<Source, UUID> {

	List<Source> findAllByOrderByName();

}
