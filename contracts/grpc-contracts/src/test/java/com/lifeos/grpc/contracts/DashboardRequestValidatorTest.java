package com.lifeos.grpc.contracts;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.lifeos.grpc.v1.DashboardRequestValidator;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DashboardRequestValidatorTest {

    @Test
    void rejectsNullRequests() {
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.validate(null));
    }

    @Test
    void acceptsTheInclusivePeriodBoundaries() {
        assertDoesNotThrow(() -> DashboardRequestValidator.validate(request(1)));
        assertDoesNotThrow(() -> DashboardRequestValidator.validate(request(90)));
    }

    @Test
    void rejectsNegativeAndZeroPeriods() {
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.validate(request(-1)));
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.validate(request(0)));
    }

    @Test
    void rejectsPeriodsAboveTheMaximum() {
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.validate(request(91)));
    }

    @Test
    void requiresTheAccountsCanonicalPersonalTenant() {
        var account = UUID.randomUUID();
        var scoped = request(30).toBuilder().setAccountId(account.toString()).setTenantId(account.toString()).build();
        assertEquals(account, DashboardRequestValidator.personalAccountId(scoped));
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.personalAccountId(
                scoped.toBuilder().setTenantId(UUID.randomUUID().toString()).build()));
        assertThrows(IllegalArgumentException.class, () -> DashboardRequestValidator.personalAccountId(
                scoped.toBuilder().setAccountId("not-a-uuid").build()));
    }

    private static ScopedDashboardRequest request(int periodDays) {
        return ScopedDashboardRequest.newBuilder().setPeriodDays(periodDays).build();
    }
}
