package com.coffiness.calfit.domain.payment;

import static org.mockito.Mockito.*;

import com.coffiness.calfit.core.enums.PlanType;
import com.coffiness.calfit.core.enums.SubscriptionStatus;
import com.coffiness.calfit.domain.billing.subscription.Subscription;
import com.coffiness.calfit.domain.billing.subscription.SubscriptionReader;
import com.coffiness.calfit.domain.payment.payment.Payment;
import com.coffiness.calfit.domain.payment.payment.PaymentReader;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class PaymentSchedulerDemoSafetyTest {
  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  private final PaymentService service = mock(PaymentService.class);
  private final SubscriptionReader subscriptions = mock(SubscriptionReader.class);
  private final PaymentReader payments = mock(PaymentReader.class);
  private final PaymentScheduler scheduler =
      new PaymentScheduler(
          service,
          subscriptions,
          payments,
          new DemoWorkspaceGuard(mock(MemberRepository.class), mock(UserRepository.class)));

  @Test
  void monthlyBillingSkipsDemoAndStillBillsOrdinarySubscriptions() {
    Subscription demo = subscription(DEMO);
    Subscription ordinary = subscription("ordinary-workspace");
    when(subscriptions.findActiveByPlanType(PlanType.ENTERPRISE))
        .thenReturn(List.of(demo, ordinary));
    scheduler.monthlyBilling();
    verify(service).processMonthlyBilling("ordinary-workspace");
    verify(service, never()).processMonthlyBilling(DEMO);
  }

  @Test
  void retrySkipsDemoEvenWhenRetryableDataAlreadyExists() {
    Payment demo = payment(1L, DEMO);
    Payment ordinary = payment(2L, "ordinary-workspace");
    when(payments.findRetryablePayments()).thenReturn(List.of(demo, ordinary));
    scheduler.retryFailedPayments();
    verify(service).retryFailedPayment(2L);
    verify(service, never()).retryFailedPayment(1L);
  }

  @Test
  void overdueSchedulerCannotMutateDemoSubscription() {
    Payment demo = payment(1L, DEMO);
    Payment ordinary = payment(2L, "ordinary-workspace");
    when(payments.findRetryablePayments()).thenReturn(List.of(demo, ordinary));
    scheduler.suspendOverdueSubscriptions();
    verify(service).suspendSubscription("ordinary-workspace");
    verify(service, never()).suspendSubscription(DEMO);
  }

  private Subscription subscription(String workspace) {
    Subscription result = mock(Subscription.class);
    when(result.workspaceId()).thenReturn(workspace);
    when(result.subscriptionStatus()).thenReturn(SubscriptionStatus.ACTIVE);
    return result;
  }

  private Payment payment(long id, String workspace) {
    Payment result = mock(Payment.class);
    when(result.id()).thenReturn(id);
    when(result.workspaceId()).thenReturn(workspace);
    when(result.retryCount()).thenReturn(2);
    when(result.nextRetryAt()).thenReturn(LocalDateTime.now().minusDays(1));
    return result;
  }
}
