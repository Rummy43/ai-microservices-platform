package com.ramesh.ai_service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Boots the context against a real PostgreSQL with the pgvector extension (Flyway
 * enables it), so no local database is needed. The LLM and vector store are mocked:
 * this test checks wiring and schema, not model calls.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class AiServiceApplicationTests {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @MockitoBean
    private ChatClient chatClient;

    @MockitoBean
    private VectorStore vectorStore;

    @Test
    void contextLoads() {
    }
}
