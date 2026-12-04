package com.lifeos.identity.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserAccountRepositoryTest {

    @Autowired
    private UserAccountRepository repository;

    @Test
    void findByEmailReturnsPersistedAccount() {
        repository.save(new UserAccount("grace@example.com", "Grace Hopper"));

        assertThat(repository.findByEmail("grace@example.com"))
                .isPresent()
                .get()
                .satisfies(account -> assertThat(account.getDisplayName()).isEqualTo("Grace Hopper"));
    }

    @Test
    void existsByEmailIsFalseForUnknownEmail() {
        assertThat(repository.existsByEmail("nobody@example.com")).isFalse();
    }

    @Test
    void emailUniqueConstraintRejectsDuplicateAccounts() {
        String email = "duplicate-" + UUID.randomUUID() + "@example.com";
        repository.saveAndFlush(new UserAccount(email, "Ada Lovelace"));

        assertThatThrownBy(() -> repository.saveAndFlush(new UserAccount(email, "Ada Byron")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
