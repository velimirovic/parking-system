package com.sep.psp.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sep.psp.audit.AuditService;
import com.sep.psp.common.exception.ApiException;
import com.sep.psp.merchant.Merchant;
import com.sep.psp.paymentmethod.PaymentMethod;
import com.sep.psp.plugin.PluginDtos.RefundResponse;
import com.sep.psp.transaction.PspTransaction;
import com.sep.psp.transaction.PspTransactionRepository;
import com.sep.psp.transaction.TransactionStatus;
import com.sep.psp.transaction.TransactionStatusService;

class RefundServiceTest {

    private static final String ORDER = "PRK-1";

    private final RefundRepository repository = mock(RefundRepository.class);
    private final PspTransactionRepository transactions = mock(PspTransactionRepository.class);
    private final TransactionStatusService statusService = mock(TransactionStatusService.class);
    private final RefundService service = new RefundService(repository, transactions, statusService,
            mock(AuditService.class));
    private final Merchant merchant = new Merchant();
    private final PspTransaction tx = new PspTransaction();
    private final PaymentMethod method = new PaymentMethod();

    @BeforeEach
    void setUp() {
        merchant.setId(UUID.randomUUID());
        merchant.setMerchantCode("MRC-1");
        method.setCode("CARD");
        method.setSupportsRefund(true);
        tx.setId(UUID.randomUUID());
        tx.setMerchantOrderId(ORDER);
        tx.setPaymentMethod(method);
        tx.setAmount(new BigDecimal("60.00"));
        tx.setCurrency("RSD");
        tx.setStatus(TransactionStatus.SUCCESS);
        when(transactions.findByMerchantIdAndMerchantOrderId(merchant.getId(), ORDER)).thenReturn(Optional.of(tx));
        when(transactions.findByIdForUpdate(tx.getId())).thenReturn(Optional.of(tx));
        when(repository.findByTransactionId(tx.getId())).thenReturn(Optional.empty());
    }

    private Refund pending() {
        Refund refund = new Refund();
        refund.setId(UUID.randomUUID());
        refund.setTransactionId(tx.getId());
        refund.setStatus(RefundStatus.PENDING);
        when(repository.findById(refund.getId())).thenReturn(Optional.of(refund));
        return refund;
    }

    @Test
    void refundsFullAmountOfTheTransaction() {
        RefundService.RefundResult result = service.request(merchant, ORDER, "razlog");
        assertThat(result.created()).isTrue();
        assertThat(result.refund().getAmount()).isEqualByComparingTo("60.00");
        assertThat(result.refund().getStatus()).isEqualTo(RefundStatus.PENDING);
    }

    @Test
    void repeatedRequestReturnsTheSameRefund() {
        Refund existing = pending();
        when(repository.findByTransactionId(tx.getId())).thenReturn(Optional.of(existing));
        RefundService.RefundResult result = service.request(merchant, ORDER, "razlog");
        assertThat(result.created()).isFalse();
        assertThat(result.refund()).isSameAs(existing);
        verify(repository, never()).save(any());
    }

    @Test
    void onlyPaidTransactionWithRefundableMethodCanBeRefunded() {
        tx.setStatus(TransactionStatus.FAILED);
        assertThatThrownBy(() -> service.request(merchant, ORDER, null)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("NOT_REFUNDABLE");
        tx.setStatus(TransactionStatus.SUCCESS);
        method.setSupportsRefund(false);
        assertThatThrownBy(() -> service.request(merchant, ORDER, null)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("REFUND_NOT_SUPPORTED");
    }

    @Test
    void completedRefundChangesTransactionOnlyOnce() {
        Refund refund = pending();
        service.applyResult(refund.getId(), new RefundResponse("COMPLETED", "GTX-R", null));
        service.applyResult(refund.getId(), new RefundResponse("COMPLETED", "GTX-R", null));
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.COMPLETED);
        verify(statusService).refund(tx, "GTX-R");
    }

    @Test
    void unavailablePluginKeepsRefundPending() {
        Refund refund = pending();
        service.applyResult(refund.getId(), null);
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(refund.getAttemptCount()).isEqualTo(1);
        assertThat(refund.getNextAttemptAt()).isAfter(Instant.now());
        verify(statusService, never()).refund(any(), any());
    }
}
