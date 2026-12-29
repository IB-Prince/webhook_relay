# Project rules

- Stack: Java 21, Spring Boot 4.2 (use the latest stable 4.2.x patch), Maven, PostgreSQL, Flyway, Spring Data JPA, Spring Security, Docker Compose.
- Check current Spring Boot 4 documentation before using an API. Do not rely on Spring Boot 3 examples.
- One deployable service. Organise packages by feature, not by layer.
- Controllers accept and return DTOs (Java records), never JPA entities.
- Validate all input. Return errors in the RFC 9457 problem details format.
- Enforce important business rules in the database as well as in Java.
- Store times in UTC. Store money as whole minor units, never as floating point.
- Read secrets from environment variables. Commit .env.example, never .env.
- Test against real PostgreSQL with Testcontainers. Do not use H2.
- Write a failing test before each business rule. Never delete or weaken a test to make it pass.
- Add OpenAPI docs, a health endpoint and structured logs.
- Add a GitHub Actions workflow that builds and runs all tests on every push.
- Keep the code simple. No Kafka, Kubernetes or extra services unless I ask.

# How to work with me

- Show a short plan and wait for my approval before each phase.
- Work in small steps. Run the full test suite after each step and show me the result.
- After each step, explain the main decision in 3 sentences and suggest a commit message. I will commit it myself.
- Never invent benchmark numbers, users or customers in the README. Only state what we measured.
- Tell me when you are unsure or when a requirement is a bad idea.
