package com.sep.bank.paymentrequest;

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
import org.mockito.ArgumentCaptor;

import com.sep.bank.account.AccountRepository;
import com.sep.bank.common.exception.ApiException;
import com.sep.bank.paymentrequest.PspApiDtos.RefundPaymentRequest;
import com.sep.bank.transaction.BankTransaction;
import com.sep.bank.transaction.BankTransactionRepository;

class RefundServiceTest {

    private static final Instant TS = Instant.parse("2026-12-22T11:00:00Z");

    private final PaymentRequestRepository requests = mock(PaymentRequestRepository.class);
    private final BankTransactionRepository transactions = mock(BankTransactionRepository.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final RefundService service = new RefundService(requests, transactions, accounts);
    private final BankTransaction payment = new BankTransaction();

    @BeforeEach
    void setUp() {
        PaymentRequest request = new PaymentRequest();
        request.setId(UUID.randomUUID());
        request.setPaymentId("PAY-1");
        payment.setPaymentRequestId(request.getId());
        payment.setPayerAccountId(UUID.randomUUID());
        payment.setAmount(new BigDecimal("10.00"));
        payment.setCurrency("EUR");
        payment.setDebitAmount(new BigDecimal("1171.50"));
        payment.setDebitCurrency("RSD");
        payment.setStatus("RESERVED");
        when(requests.findByMerchantCodeAndStanAndPspTimestamp("BNK-1", "000001", TS)).thenReturn(Optional.of(request));
        when(requests.findByPaymentIdForUpdate("PAY-1")).thenReturn(Optional.of(request));
        when(transactions.findRefund(request.getId())).thenReturn(Optional.empty());
        when(transactions.findPayment(request.getId())).thenReturn(Optional.of(payment));
        when(accounts.release(any(), any())).thenReturn(1);
    }

    private static RefundPaymentRequest input(String amount) {
        return new RefundPaymentRequest("BNK-1", "000001", TS, new BigDecimal(amount), "EUR");
    }

    @Test
    void releasesExactlyTheReservedAmountInPayerCurrency() {
        service.refund(input("10.00"));
        verify(accounts).release(payment.getPayerAccountId(), new BigDecimal("1171.50"));
        ArgumentCaptor<BankTransaction> saved = ArgumentCaptor.forClass(BankTransaction.class);
        verify(transactions).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("REFUND");
        assertThat(saved.getValue().getStatus()).isEqualTo("REFUNDED");
    }

    @Test
    void repeatedRequestDoesNotReturnMoneyTwice() {
        BankTransaction refund = new BankTransaction();
        refund.setGlobalTransactionId("GTX-R");
        refund.setStatus("REFUNDED");
        when(transactions.findRefund(payment.getPaymentRequestId())).thenReturn(Optional.of(refund));
        assertThat(service.refund(input("10.00")).globalTransactionId()).isEqualTo("GTX-R");
        verify(accounts, never()).release(any(), any());
    }

    @Test
    void declinedPaymentOrWrongAmountIsRejected() {
        assertThatThrownBy(() -> service.refund(input("99.00"))).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("AMOUNT_MISMATCH");
        payment.setStatus("DECLINED");
        assertThatThrownBy(() -> service.refund(input("10.00"))).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("NOT_REFUNDABLE");
        verify(accounts, never()).release(any(), any());
    }
}
