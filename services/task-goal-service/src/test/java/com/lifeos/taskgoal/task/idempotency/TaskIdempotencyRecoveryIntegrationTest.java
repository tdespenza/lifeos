package com.lifeos.taskgoal.task.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lifeos.taskgoal.authorization.TaskAccessService;
import com.lifeos.taskgoal.authorization.TaskSubject;
import com.lifeos.taskgoal.task.TaskLifecycleResult;
import com.lifeos.taskgoal.task.TaskRepository;
import com.lifeos.taskgoal.task.TaskService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Verifies recovery of a separately committed Task create reservation after an interrupted process. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:task-idempotency-recovery;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=task-goal-test-password",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration-h2",
    "identity.workload-token=integration-test-workload-token",
    "task-goal.assistant-tool.workload-token=assistant-test-workload-token"
})
@AutoConfigureMockMvc
class TaskIdempotencyRecoveryIntegrationTest {

    @Autowired private MockMvc mockMvc;

    private static final String ACCESS_TOKEN_PROOF =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskCommandIdempotencyTransactions transactions;

    @Autowired
    private TaskCommandIdempotencyRepository idempotencyRepository;

    @Autowired
    private TaskRepository taskRepository;

    @MockitoBean
    private TaskAccessService accessService;

    private TaskSubject subject;

    @BeforeEach
    void setUp() {
        idempotencyRepository.deleteAll();
        taskRepository.deleteAll();
        subject = new TaskSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ACCESS_TOKEN_PROOF);
    }

    @Test
    void editedInternalRequestConflictsAndMatchingRetryRecoversTask() throws Exception {
        String key = "task-recovery-key";
        String title = "Recover durable reservation";
        UUID reservedTaskId = UUID.randomUUID();
        transactions.reserve(
                subject.accountId(),
                subject.tenantId(),
                TaskCommandOperation.CREATE,
                "create",
                reservedTaskId,
                TaskCommandFingerprint.keyHash(key),
                TaskCommandFingerprint.requestFingerprint(reservedTaskId, TaskCommandOperation.CREATE, null, title),
                null);

        String editedRequest = """
                {"subjectId":"%s","sessionId":"%s","authenticationMethod":"password",
                 "accessTokenProof":"%s","title":"Edited draft"}
                """.formatted(subject.accountId(), subject.sessionId(), subject.accessTokenProof());
        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(post("/api/v1/internal/assistant/tasks")
                            .header("X-LifeOS-Workload-Identity", "ai-assistant-service")
                            .header("X-LifeOS-Workload-Token", "assistant-test-workload-token")
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(editedRequest))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("Idempotency key conflicts with an existing request"));
        }
        assertThat(taskRepository.count()).isZero();
        assertThat(idempotencyRepository.count()).isEqualTo(1L);

        TaskLifecycleResult recovered = taskService.create(subject, title, key);

        assertThat(recovered.id()).isEqualTo(reservedTaskId);
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(idempotencyRepository.count()).isEqualTo(1L);
        assertThat(idempotencyRepository.findAll().getFirst().isCompleted()).isTrue();
    }
}
