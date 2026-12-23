package com.sep.parking.refund;

import com.sep.parking.transaction.PaymentTransactionRepository;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodicno salje PSP-u otvorene refundacije i proverava one koje su u toku. */
@Component
public class RefundJob {

    private static final Logger log = LoggerFactory.getLogger(RefundJob.class);
    private static final int BATCH = 20;

    private final PaymentTransactionRepository transactions;
    private final RefundService refunds;
    private final Clock clock;

    public RefundJob(PaymentTransactionRepository transactions, RefundService refunds, Clock clock) {
        this.transactions = transactions;
        this.refunds = refunds;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.refunds.interval-millis:10000}",
            initialDelayString = "${app.refunds.interval-millis:10000}")
    public void processDue() {
        for (String orderId : transactions.findRefundsDue(clock.instant(), PageRequest.of(0, BATCH))) {
            try {
                refunds.process(orderId);
            } catch (RuntimeException e) {
                log.warn("Povracaj za nalog {} nije obradjen (pokusace se ponovo): {}", orderId, e.getMessage());
            }
        }
    }
}
