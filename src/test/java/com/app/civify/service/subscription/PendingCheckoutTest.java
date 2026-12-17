package com.app.civify.service.subscription;

import com.app.civify.entity.User;
import com.app.civify.entity.enums.SubscriptionStatus;
import com.app.civify.entity.plans.SubscriptionPlan;
import com.app.civify.entity.plans.UserSubscription;
import com.app.civify.exception.BadRequestException;
import com.app.civify.repository.plans.SubscriptionPlanRepository;
import com.app.civify.repository.plans.UserSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

// A failed or abandoned checkout must not block the next payment attempt.
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PendingCheckoutTest {
    @Mock SubscriptionPlanRepository plans;
    @Mock UserSubscriptionRepository subscriptions;
    @InjectMocks SubscriptionServiceImpl service;

    private final User user = new User();
    private final SubscriptionPlan plan = new SubscriptionPlan();

    @BeforeEach
    void setUp() {
        user.setId(7L);
        plan.setId(3L);
        plan.setName("Pro");
        when(plans.findById(3L)).thenReturn(Optional.of(plan));
        when(subscriptions.findByUserIdAndPlanIdAndStatus(any(), any(), any())).thenReturn(Optional.empty());
        when(subscriptions.save(any(UserSubscription.class))).thenAnswer(call -> call.getArgument(0));
    }

    private UserSubscription pending(LocalDateTime createdAt) {
        var subscription = new UserSubscription();
        subscription.setStatus(SubscriptionStatus.PENDING);
        subscription.setCreatedAt(createdAt);
        return subscription;
    }

    private UserSubscription active() {
        var current = new UserSubscription();
        var currentPlan = new SubscriptionPlan();
        currentPlan.setId(2L);
        currentPlan.setName("Basic");
        current.setPlan(currentPlan);
        current.setStatus(SubscriptionStatus.ACTIVE);
        current.setAutoRenew(true);
        current.setEndDate(LocalDateTime.now().plusDays(10));
        return current;
    }

    @Test
    void cancelsEveryStalePendingCheckout() {
        var first = pending(LocalDateTime.now().minusMinutes(5));
        var second = pending(LocalDateTime.now().minusHours(2));
        var untimed = pending(null);
        when(subscriptions.findByUserIdAndStatus(7L, SubscriptionStatus.PENDING)).thenReturn(List.of(first, second, untimed));
        when(subscriptions.findByUserIdAndStatus(7L, SubscriptionStatus.ACTIVE)).thenReturn(List.of());

        var created = service.createSubscription(user, 3L, null, false);

        assertEquals(SubscriptionStatus.CANCELLED, first.getStatus());
        assertEquals(SubscriptionStatus.CANCELLED, second.getStatus());
        assertEquals(SubscriptionStatus.CANCELLED, untimed.getStatus());
        assertEquals(SubscriptionStatus.PENDING, created.getStatus());
    }

    @Test
    void blocksOnlyAnImmediateSecondSubmit() {
        when(subscriptions.findByUserIdAndStatus(7L, SubscriptionStatus.PENDING))
            .thenReturn(List.of(pending(LocalDateTime.now().minusSeconds(2))));
        assertThrows(BadRequestException.class, () -> service.createSubscription(user, 3L, null, false));
    }

    @Test
    void startingAnUpgradeKeepsCurrentAutoRenew() {
        var current = active();
        when(subscriptions.findByUserIdAndStatus(7L, SubscriptionStatus.PENDING)).thenReturn(List.of());
        when(subscriptions.findByUserIdAndStatus(7L, SubscriptionStatus.ACTIVE)).thenReturn(List.of(current));

        var created = service.createSubscription(user, 3L, null, false);

        assertTrue(current.getAutoRenew());
        assertEquals(current.getEndDate(), created.getStartDate());
    }
}
